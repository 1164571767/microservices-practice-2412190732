package main

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"slices"
	"strings"
)

type identity struct {
	ID    string   `json:"id"`
	Roles []string `json:"roles"`
}

type identityKey struct{}

func publicAuth(method, requestPath string) bool {
	if method != http.MethodPost {
		return false
	}
	switch requestPath {
	case "/api/auth/register", "/api/auth/login", "/api/auth/refresh":
		return true
	}
	return false
}

func (g *gateway) authorize(w http.ResponseWriter, r *http.Request, requestPath string) (*http.Request, bool) {
	verified, status := g.authenticate(r)
	switch status {
	case http.StatusUnauthorized:
		w.Header().Set("WWW-Authenticate", "Bearer")
		writeError(w, status, "AUTH_UNAUTHENTICATED", "Valid access token required")
		return r, false
	case http.StatusServiceUnavailable:
		writeError(w, status, "DEPENDENCY_UNAVAILABLE", "Identity service unavailable")
		return r, false
	}
	employeeAdmin := requestPath == "/api/identity/employees" || strings.HasPrefix(requestPath, "/api/identity/employees/")
	createUser := r.Method == http.MethodPost && requestPath == "/api/identity/users"
	if (employeeAdmin || createUser) && !slices.Contains(verified.Roles, "ADMIN") {
		writeError(w, http.StatusForbidden, "AUTH_FORBIDDEN", "ADMIN role required")
		return r, false
	}
	return r.WithContext(context.WithValue(r.Context(), identityKey{}, verified)), true
}

func (g *gateway) authenticate(r *http.Request) (identity, int) {
	var verified identity
	values := r.Header.Values("Authorization")
	if len(values) != 1 {
		return verified, http.StatusUnauthorized
	}
	scheme, token, _ := strings.Cut(values[0], " ")
	if !strings.EqualFold(scheme, "Bearer") || token == "" || strings.ContainsAny(token, " \t,") {
		return verified, http.StatusUnauthorized
	}
	request, err := http.NewRequestWithContext(r.Context(), http.MethodGet, g.profileURL, nil)
	if err != nil {
		return verified, http.StatusServiceUnavailable
	}
	request.Header.Set("Authorization", values[0])
	response, err := g.authClient.Do(request)
	if err != nil {
		return verified, http.StatusServiceUnavailable
	}
	defer response.Body.Close()
	if response.StatusCode == http.StatusUnauthorized {
		_, _ = io.Copy(io.Discard, io.LimitReader(response.Body, 8192))
		return verified, http.StatusUnauthorized
	}
	if response.StatusCode != http.StatusOK {
		return verified, http.StatusServiceUnavailable
	}
	body, err := io.ReadAll(io.LimitReader(response.Body, 8193))
	if err != nil || len(body) > 8192 || json.Unmarshal(body, &verified) != nil || verified.ID == "" || len(verified.Roles) == 0 {
		return identity{}, http.StatusServiceUnavailable
	}
	return verified, http.StatusOK
}

func isIdentityHeader(name string) bool {
	name = strings.ToLower(strings.ReplaceAll(name, "_", "-"))
	switch name {
	case "x-service-token", "remote-user", "x-remote-user", "x-forwarded-user", "x-user", "x-role", "x-roles":
		return true
	}
	return strings.HasPrefix(name, "x-user-") || strings.HasPrefix(name, "x-auth-") ||
		strings.HasPrefix(name, "x-authenticated-") || strings.HasPrefix(name, "x-identity-")
}
