"""Book a real appointment and verify its owner's asynchronous notification."""

import argparse
import base64
from contextlib import contextmanager
from datetime import datetime, timedelta, timezone
import json
import secrets
import subprocess
import sys
import time
import uuid
from urllib.request import Request, urlopen

import microservices_smoke as api


QUEUE = 'petcare.notification.appointment-booked.v1'
NOTIFICATIONS = '/api/notification/notifications'
APPOINTMENTS = '/api/appointment/appointments'


def poll(check, description, timeout=45):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        result = check()
        if result:
            return result
        time.sleep(1)
    raise AssertionError(f'timed out waiting for {description}')


def fixtures():
    settings = api.SETTINGS
    admin = api.login(settings['BOOTSTRAP_ADMIN_USERNAME'], settings['BOOTSTRAP_ADMIN_PASSWORD'])
    stamp = uuid.uuid4().hex[:12]
    owner_name = 'w11.owner.' + stamp
    password = 'W11a!' + secrets.token_hex(12)
    phone = '1' + str(secrets.randbelow(10**14)).zfill(14)
    api.request('identity', 'POST', '/api/auth/register', {
        'username': owner_name, 'phone': phone, 'password': password,
        'displayName': '消息验收主人',
    }, expected=201)
    owner = api.login(owner_name, password)
    api.request('patient', 'PUT', '/api/owner/me', {
        'name': '消息验收主人', 'phone': phone, 'address': '杭州',
    }, owner)
    pet = api.request('patient', 'POST', '/api/owner/pets', {
        'name': '消息验收宠物', 'species': '犬', 'birthDate': '2022-05-01', 'weightKg': 5.5,
    }, owner, 201)
    doctor = api.request('identity', 'POST', '/api/identity/users', {
        'username': 'w11.doctor.' + stamp,
        'phone': '2' + str(secrets.randbelow(10**14)).zfill(14),
        'password': 'W11a!' + secrets.token_hex(12), 'displayName': '消息验收医生',
        'roles': ['DOCTOR'],
    }, admin, 201)
    start = (datetime.now(timezone.utc) + timedelta(minutes=20)).replace(second=0, microsecond=0)
    end = start + timedelta(minutes=15)
    booking = {'petId': pet['id'], 'doctorId': doctor['id'],
               'startAt': start.isoformat(), 'endAt': end.isoformat()}
    api.request('clinic', 'POST', '/api/appointment/schedules', {
        'doctorId': doctor['id'], 'startAt': booking['startAt'], 'endAt': booking['endAt'],
        'slotMinutes': 15,
    }, admin, 201)
    return owner, booking, 'week11-' + stamp


def queue_info():
    settings = api.SETTINGS
    port = settings.get('RABBITMQ_MANAGEMENT_PORT', '15672')
    base = settings.get('RABBITMQ_MANAGEMENT_URL', f'http://127.0.0.1:{port}').rstrip('/')
    credentials = settings.get('RABBITMQ_USERNAME', 'petcare') + ':' + settings['RABBITMQ_PASSWORD']
    authorization = 'Basic ' + base64.b64encode(credentials.encode()).decode()
    request = Request(f'{base}/api/queues/%2F/{QUEUE}', headers={'Authorization': authorization})
    with urlopen(request, timeout=5) as response:
        return json.load(response)


@contextmanager
def pause_delivery(enabled):
    if not enabled:
        yield None
        return
    queue = queue_info()
    assert queue['consumers'] > 0 and queue['messages'] == 0, 'start with an active, empty queue'
    compose = ['docker', 'compose']
    try:
        subprocess.run([*compose, 'stop', 'notification-service'], check=True)
        poll(lambda: queue_info()['consumers'] == 0, 'notification consumer to stop')
        print(f'RabbitMQ baseline: {QUEUE} Ready=0, Consumers=0', flush=True)
        yield queue['messages_ready']
    finally:
        subprocess.run(
            [*compose, 'start', '--wait', '--wait-timeout', '120', 'notification-service'],
            check=True,
        )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--verify-buffering', action='store_true',
                        help='On an isolated Compose stack, stop and restart notification-service')
    args = parser.parse_args()
    port = api.SETTINGS.get('APP_PORT', '8080')
    api.GATEWAY = api.SETTINGS.get('GATEWAY_URL', f'http://127.0.0.1:{port}').rstrip('/')
    owner, booking, key = fixtures()
    baseline = api.request('notification', 'GET', NOTIFICATIONS, token=owner)
    assert baseline['totalElements'] == 0, 'new test owner should have an empty inbox'
    print('Notification API before booking: totalElements=0', flush=True)

    with pause_delivery(args.verify_buffering) as ready_before:
        appointment = api.request('clinic', 'POST', APPOINTMENTS, booking, owner, 201, key)
        replay = api.request('clinic', 'POST', APPOINTMENTS, booking, owner, 201, key)
        appointment_id = appointment['id']
        assert replay['id'] == appointment_id, 'booking replay returned a different appointment'
        print(f'Booking HTTP 201 and idempotent replay: appointmentId={appointment_id}', flush=True)
        if ready_before is not None:
            poll(lambda: queue_info()['messages_ready'] >= ready_before + 1, 'one queued event')
            queue = queue_info()
            assert queue['messages_ready'] == ready_before + 1, 'expected exactly one queued event'
            assert queue['consumers'] == 0, 'consumer should remain stopped'
            print(f'RabbitMQ buffered: {QUEUE} Ready=1, Consumers=0', flush=True)

    def find_notification():
        page = api.request('notification', 'GET', NOTIFICATIONS, token=owner)
        matches = [row for row in page['items'] if row['sourceId'] == appointment_id
                   and row['type'] == 'APPOINTMENT_BOOKED']
        assert len(matches) <= 1, 'found duplicate booking notifications'
        return matches[0] if matches else None

    notification = poll(find_notification, 'APPOINTMENT_BOOKED notification')
    print('Notification API after consumption: matching=1, '
          f"type={notification['type']}, sourceId={notification['sourceId']}, "
          f"notificationId={notification['id']}", flush=True)
    if args.verify_buffering:
        poll(lambda: queue_info()['messages'] == 0, 'queue to drain after acknowledgment')
        print('RabbitMQ acknowledged: Ready=0, Unacked=0', flush=True)
    print('PASS appointment-to-notification flow', flush=True)


if __name__ == '__main__':
    try:
        main()
    except (AssertionError, OSError, ValueError, KeyError, subprocess.CalledProcessError) as error:
        print(f'FAIL {error}', file=sys.stderr)
        sys.exit(1)
