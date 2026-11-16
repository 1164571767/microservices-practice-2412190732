package main

import (
	"crypto/rand"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"log"
	"net"
	"net/http"
	"net/http/httputil"
	"net/url"
	"os"
	"path"
	"strings"
	"time"
)

const maxBodySize = 1 << 20

type gateway struct {
	routes      map[string]*httputil.ReverseProxy
	profileURL  string
	authClient  *http.Client
	publicFiles fs.FS
}

func main() {
	var routes map[string]string
	if err := json.Unmarshal([]byte(os.Getenv("GATEWAY_ROUTES")), &routes); err != nil {
		log.Fatal("GATEWAY_ROUTES must map API prefixes to HTTP origins")
	}
	address := os.Getenv("GATEWAY_ADDR")
	if address == "" {
		address = ":8080"
	}
	publicDir := os.Getenv("GATEWAY_PUBLIC_DIR")
	if publicDir == "" {
		publicDir = "public"
	}
	handler, err := newGateway(routes, os.DirFS(publicDir))
	if err != nil {
		log.Fatal(err)
	}
	server := &http.Server{
		Addr:              address,
		Handler:           handler,
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       15 * time.Second,
		WriteTimeout:      45 * time.Second,
		IdleTimeout:       60 * time.Second,
	}
	log.Printf("Gateway listening on %s", address)
	log.Fatal(server.ListenAndServe())
}

func newGateway(routes map[string]string, publicFiles fs.FS) (*gateway, error) {
	transport := http.DefaultTransport.(*http.Transport).Clone()
	transport.Proxy = nil
	transport.DialContext = (&net.Dialer{Timeout: 3 * time.Second, KeepAlive: 30 * time.Second}).DialContext
	transport.ResponseHeaderTimeout = 30 * time.Second
	g := &gateway{
		routes: make(map[string]*httputil.ReverseProxy, len(routes)),
		authClient: &http.Client{
			Transport: transport,
			Timeout:   5 * time.Second,
			CheckRedirect: func(*http.Request, []*http.Request) error {
				return http.ErrUseLastResponse
			},
		},
		publicFiles: publicFiles,
	}
	for prefix, upstream := range routes {
		target, err := url.Parse(upstream)
		if err != nil || target.Scheme != "http" || target.Host == "" || target.User != nil ||
			target.Path != "" || target.ForceQuery || target.RawQuery != "" || target.Fragment != "" {
			return nil, fmt.Errorf("invalid upstream origin for %s", prefix)
		}
		if prefix == "/api/identity" {
			g.profileURL = target.String() + "/api/identity/me"
		}
		g.routes[prefix] = &httputil.ReverseProxy{
			Transport: transport,
			Rewrite: func(proxy *httputil.ProxyRequest) {
				proxy.SetURL(target)
				proxy.SetXForwarded()
				for name := range proxy.Out.Header {
					if isIdentityHeader(name) {
						delete(proxy.Out.Header, name)
					}
				}
				proxy.Out.Header.Del("Authorization")
				proxy.Out.Header.Set("X-Request-Id", rand.Text())
				if verified, ok := proxy.In.Context().Value(identityKey{}).(identity); ok {
					proxy.Out.Header.Set("Authorization", proxy.In.Header.Get("Authorization"))
					proxy.Out.Header.Set("X-User-Id", verified.ID)
					proxy.Out.Header.Set("X-User-Roles", strings.Join(verified.Roles, ","))
				}
			},
			ErrorHandler: func(w http.ResponseWriter, _ *http.Request, err error) {
				var tooLarge *http.MaxBytesError
				if errors.As(err, &tooLarge) {
					writeError(w, http.StatusRequestEntityTooLarge, "REQUEST_TOO_LARGE", "Request body exceeds 1 MiB")
					return
				}
				writeError(w, http.StatusServiceUnavailable, "DEPENDENCY_UNAVAILABLE", "Upstream service unavailable")
			},
		}
	}
	if g.profileURL == "" || g.routes["/api/auth"] == nil {
		return nil, errors.New("GATEWAY_ROUTES must include /api/identity and /api/auth")
	}
	return g, nil
}

func (g *gateway) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	requestPath := r.URL.Path
	if requestPath != "/" {
		requestPath = strings.TrimSuffix(requestPath, "/")
	}
	if r.URL.RawPath != "" || requestPath != path.Clean(requestPath) || strings.ContainsAny(requestPath, "\\;%") {
		writeError(w, http.StatusBadRequest, "INVALID_PATH", "Use a canonical request path")
		return
	}
	switch requestPath {
	case "/api/health", "/gateway-health":
		if !allowRead(w, r) {
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = io.WriteString(w, "{\"status\":\"UP\"}")
		return
	case "/internal", "/api":
		http.NotFound(w, r)
		return
	}
	if strings.HasPrefix(requestPath, "/internal/") {
		http.NotFound(w, r)
		return
	}
	if !strings.HasPrefix(requestPath, "/api/") {
		g.serveFrontend(w, r)
		return
	}

	domain, _, _ := strings.Cut(strings.TrimPrefix(requestPath, "/api/"), "/")
	proxy := g.routes["/api/"+domain]
	if proxy == nil {
		http.NotFound(w, r)
		return
	}
	if r.ContentLength > maxBodySize {
		writeError(w, http.StatusRequestEntityTooLarge, "REQUEST_TOO_LARGE", "Request body exceeds 1 MiB")
		return
	}
	if r.Body != nil && r.Body != http.NoBody {
		r.Body = http.MaxBytesReader(w, r.Body, maxBodySize)
	}
	if !publicAuth(r.Method, requestPath) {
		var ok bool
		r, ok = g.authorize(w, r, requestPath)
		if !ok {
			return
		}
	}
	proxy.ServeHTTP(w, r)
}

func (g *gateway) serveFrontend(w http.ResponseWriter, r *http.Request) {
	if !allowRead(w, r) {
		return
	}
	name := strings.TrimPrefix(r.URL.Path, "/")
	if info, err := fs.Stat(g.publicFiles, name); err == nil && info.Mode().IsRegular() {
		http.ServeFileFS(w, r, g.publicFiles, name)
		return
	}
	if strings.HasPrefix(name, "assets/") {
		http.NotFound(w, r)
		return
	}
	http.ServeFileFS(w, r, g.publicFiles, "index.html")
}

func allowRead(w http.ResponseWriter, r *http.Request) bool {
	if r.Method == http.MethodGet || r.Method == http.MethodHead {
		return true
	}
	w.Header().Set("Allow", "GET, HEAD")
	w.WriteHeader(http.StatusMethodNotAllowed)
	return false
}

func writeError(w http.ResponseWriter, status int, code, message string) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(map[string]string{"code": code, "message": message})
}
