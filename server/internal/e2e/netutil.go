package e2e

import (
	"fmt"
	"net"
	"net/http"
	"net/netip"
	"strings"
)

// DefaultTrustedProxies возвращает список доверенных прокси по умолчанию (loopback + bridge Docker/Podman).
func DefaultTrustedProxies() []string {
	return []string{"127.0.0.1/32", "::1/128", "172.16.0.0/12", "10.88.0.0/16", "10.89.0.0/16"}
}

// TrustedProxies содержит проверенный набор CIDR-префиксов прокси-серверов,
// от которых разрешено принимать заголовки X-Forwarded-For / X-Real-IP.
type TrustedProxies struct {
	prefixes []netip.Prefix
}

// ParseTrustedProxies разбирает список IP или CIDR-префиксов (например "127.0.0.1", "172.16.0.0/12").
func ParseTrustedProxies(entries []string) (*TrustedProxies, error) {
	tp := &TrustedProxies{prefixes: make([]netip.Prefix, 0, len(entries))}
	for _, raw := range entries {
		s := strings.TrimSpace(raw)
		if s == "" {
			continue
		}
		if strings.Contains(s, "/") {
			pfx, err := netip.ParsePrefix(s)
			if err != nil {
				return nil, fmt.Errorf("invalid trusted_proxies CIDR %q: %w", raw, err)
			}
			addr := pfx.Addr().Unmap()
			// После Unmap IPv4-mapped IPv6 теряет 96 бит; пересчитываем префикс корректно.
			if pfx.Addr().Is4In6() && pfx.Bits() >= 96 {
				tp.prefixes = append(tp.prefixes, netip.PrefixFrom(addr, pfx.Bits()-96).Masked())
			} else {
				tp.prefixes = append(tp.prefixes, netip.PrefixFrom(addr, pfx.Bits()).Masked())
			}
			continue
		}
		addr, err := netip.ParseAddr(s)
		if err != nil {
			return nil, fmt.Errorf("invalid trusted_proxies IP %q: %w", raw, err)
		}
		addr = addr.Unmap()
		tp.prefixes = append(tp.prefixes, netip.PrefixFrom(addr, addr.BitLen()))
	}
	return tp, nil
}

// Contains возвращает true, если адрес входит в доверенный список прокси.
func (tp *TrustedProxies) Contains(addr netip.Addr) bool {
	if tp == nil || !addr.IsValid() {
		return false
	}
	addr = addr.Unmap()
	for _, pfx := range tp.prefixes {
		if pfx.Contains(addr) {
			return true
		}
	}
	return false
}

// ParseAddrHost извлекает IPv4/IPv6-адрес из строки формата host или host:port.
func ParseAddrHost(raw string) (netip.Addr, bool) {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return netip.Addr{}, false
	}
	if host, _, err := net.SplitHostPort(trimmed); err == nil {
		trimmed = host
	}
	trimmed = strings.TrimPrefix(strings.TrimSuffix(trimmed, "]"), "[")
	addr, err := netip.ParseAddr(trimmed)
	if err != nil {
		return netip.Addr{}, false
	}
	return addr.Unmap(), true
}

// ResolveRemoteAddr определяет реальный IP клиента; заголовкам X-Forwarded-For / X-Real-IP
// доверяет только если прямое TCP-подключение пришло от узла из trusted.
func ResolveRemoteAddr(r *http.Request, trusted *TrustedProxies) string {
	peerAddr, peerOK := ParseAddrHost(r.RemoteAddr)
	if !peerOK {
		return strings.TrimSpace(r.RemoteAddr)
	}
	if trusted != nil && trusted.Contains(peerAddr) {
		if xff := r.Header.Get("X-Forwarded-For"); xff != "" {
			parts := strings.Split(xff, ",")
			var fallback netip.Addr
			for i := len(parts) - 1; i >= 0; i-- {
				addr, ok := ParseAddrHost(parts[i])
				if !ok {
					continue
				}
				if !fallback.IsValid() {
					fallback = addr
				}
				if !trusted.Contains(addr) {
					return addr.String()
				}
			}
			if fallback.IsValid() {
				return fallback.String()
			}
		}
		if xri := r.Header.Get("X-Real-IP"); xri != "" {
			if addr, ok := ParseAddrHost(xri); ok {
				return addr.String()
			}
		}
	}
	return peerAddr.String()
}

// UntrustedProxyHeaderPeer сообщает адрес непосредственного TCP-пира, если он прислал
// заголовки X-Forwarded-For или X-Real-IP, но не входит в trusted.
func UntrustedProxyHeaderPeer(r *http.Request, trusted *TrustedProxies) (string, bool) {
	if r == nil || (r.Header.Get("X-Forwarded-For") == "" && r.Header.Get("X-Real-IP") == "") {
		return "", false
	}
	peerAddr, ok := ParseAddrHost(r.RemoteAddr)
	if !ok {
		return "", false
	}
	if trusted != nil && trusted.Contains(peerAddr) {
		return "", false
	}
	return peerAddr.String(), true
}

// IsLoopbackHost проверяет, указывает ли адрес прослушивания (host:port) на loopback-интерфейс.
func IsLoopbackHost(listenAddr string) bool {
	host, _, err := net.SplitHostPort(strings.TrimSpace(listenAddr))
	if err != nil {
		host = strings.TrimSpace(listenAddr)
	}
	host = strings.TrimPrefix(strings.TrimSuffix(host, "]"), "[")
	if strings.EqualFold(host, "localhost") {
		return true
	}
	addr, err := netip.ParseAddr(host)
	if err != nil {
		return false
	}
	return addr.Unmap().IsLoopback()
}
