FROM node:24-alpine AS frontend
WORKDIR /frontend
COPY frontend/package.json frontend/package-lock.json ./
RUN --mount=type=cache,id=petcare-npm,sharing=locked,target=/root/.npm npm ci --prefer-offline --fetch-timeout=60000 --fetch-retries=1
COPY frontend/ ./
RUN npm run build

FROM golang:1.26-alpine AS gateway
WORKDIR /src
COPY services/gateway-service/go.mod services/gateway-service/*.go ./
RUN CGO_ENABLED=0 go build -trimpath -o /out/gateway-service .

FROM alpine:3.23
WORKDIR /app
COPY --from=gateway /out/gateway-service /usr/local/bin/gateway-service
COPY --from=frontend /frontend/dist ./public
USER 65534:65534
EXPOSE 8080
ENTRYPOINT ["gateway-service"]
