package main

import (
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"testing/fstest"
)

func TestGatewayRoutesAndEnforcesIdentity(t *testing.T) {
	var forwards atomic.Int32
	identityServer := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/api/identity/me" {
			switch r.Header.Get("Authorization") {
			case "Bearer owner":
				fmt.Fprint(w, "{\"id\":\"owner-id\",\"roles\":[\"OWNER\"]}")
			case "Bearer admin":
				fmt.Fprint(w, "{\"id\":\"admin-id\",\"roles\":[\"ADMIN\"]}")
			case "Bearer unavailable":
				w.WriteHeader(http.StatusServiceUnavailable)
			default:
				w.WriteHeader(http.StatusUnauthorized)
			}
			return
		}
		forwards.Add(1)
		if r.URL.Path == "/api/auth/login" && r.Header.Get("Authorization") != "" {
			t.Error("public login forwarded the client Authorization header")
		}
		w.WriteHeader(http.StatusNoContent)
	}))
	t.Cleanup(identityServer.Close)
	patientServer := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		forwards.Add(1)
		if r.Method != http.MethodPut || r.URL.RequestURI() != "/api/owner/pets/abc?size=1" {
			t.Errorf("wrong request forwarded: %s %s", r.Method, r.URL.RequestURI())
		}
		if body, _ := io.ReadAll(r.Body); string(body) != "{}" {
			t.Errorf("wrong body forwarded: %q", body)
		}
		if r.Header.Get("X-User-Id") != "owner-id" || r.Header.Get("X-User-Roles") != "OWNER" ||
			r.Header.Get("Authorization") != "Bearer owner" {
			t.Errorf("missing verified OWNER identity")
		}
		for _, header := range []string{"X-Auth-Role", "X_Service_Token", "X-Forwarded-User"} {
			if r.Header.Get(header) != "" {
				t.Errorf("untrusted %s reached the upstream", header)
			}
		}
		w.WriteHeader(http.StatusCreated)
	}))
	t.Cleanup(patientServer.Close)
	g, err := newGateway(map[string]string{
		"/api/auth": identityServer.URL, "/api/identity": identityServer.URL, "/api/owner": patientServer.URL,
	}, fstest.MapFS{"index.html": {Data: []byte("PetCare")}})
	if err != nil {
		t.Fatal(err)
	}

	for _, tc := range []struct {
		name, method, path, token string
		status, forwards          int
	}{
		{"liveness", "GET", "/api/health", "", 200, 0},
		{"frontend deep link", "GET", "/settings/users", "", 200, 0},
		{"login", "POST", "/api/auth/login", "stale", 204, 1},
		{"missing token", "GET", "/api/identity/employees", "", 401, 0},
		{"invalid token", "GET", "/api/identity/employees", "invalid", 401, 0},
		{"identity unavailable", "GET", "/api/identity/employees", "unavailable", 503, 0},
		{"low role", "GET", "/api/identity/employees", "owner", 403, 0},
		{"admin role", "GET", "/api/identity/employees", "admin", 204, 1},
		{"employees descendant", "POST", "/api/identity/employees/abc/password-reset", "owner", 403, 0},
		{"create users", "POST", "/api/identity/users", "owner", 403, 0},
		{"protected forwarding", "PUT", "/api/owner/pets/abc?size=1", "owner", 201, 1},
		{"normalization rejected", "GET", "/api/identity/employees//", "owner", 400, 0},
		{"internal blocked", "GET", "/internal/identity", "admin", 404, 0},
		{"unknown prefix", "GET", "/api/ownership", "owner", 404, 0},
	} {
		t.Run(tc.name, func(t *testing.T) {
			w := httptest.NewRecorder()
			r := httptest.NewRequest(tc.method, tc.path, strings.NewReader("{}"))
			if tc.token != "" {
				r.Header.Set("Authorization", "Bearer "+tc.token)
			}
			for _, header := range []string{"X-User-Id", "X-User-Roles", "X-Auth-Role", "X_Service_Token", "X-Forwarded-User"} {
				r.Header.Set(header, "admin")
			}
			forwards.Store(0)
			g.ServeHTTP(w, r)
			if w.Code != tc.status || int(forwards.Load()) != tc.forwards {
				t.Errorf("got status %d and %d forwarded requests, want %d and %d", w.Code, forwards.Load(), tc.status, tc.forwards)
			}
		})
	}
}
