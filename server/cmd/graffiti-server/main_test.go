package main

import "testing"

func TestHealthcheckURLFormatsIPv4IPv6AndTLS(t *testing.T) {
	cases := []struct {
		addr string
		tls  bool
		want string
	}{
		{"0.0.0.0:8080", false, "http://127.0.0.1:8080/healthz"},
		{"127.0.0.1:9090", false, "http://127.0.0.1:9090/healthz"},
		{"[::1]:8080", false, "http://[::1]:8080/healthz"},
		{"[::]:8443", true, "https://[::1]:8443/healthz"},
		{":8080", false, "http://127.0.0.1:8080/healthz"},
	}
	for _, tc := range cases {
		if got := healthcheckURL(tc.addr, tc.tls); got != tc.want {
			t.Fatalf("healthcheckURL(%q, %v) = %q, want %q", tc.addr, tc.tls, got, tc.want)
		}
	}
}
