package mirrors

import (
	"errors"
	"fmt"
	"net"
	"net/netip"
	"strconv"
	"strings"
)

// DefaultPort — стандартный порт Minecraft.
const DefaultPort = 25565

// NormalizeAddress приводит адрес сервера Minecraft к каноническому виду:
// нижний регистр, удаление хвостовой точки у хоста, подстановка порта 25565 по умолчанию.
func NormalizeAddress(raw string) (string, error) {
	s := strings.TrimSpace(raw)
	if s == "" {
		return "", errors.New("empty server address")
	}
	if strings.ContainsAny(s, " \t\r\n/\\") {
		return "", fmt.Errorf("invalid characters in address %q", raw)
	}

	var host, portStr string
	if strings.HasPrefix(s, "[") {
		h, p, err := net.SplitHostPort(s)
		if err != nil {
			// Может быть "[::1]" без порта.
			if strings.HasSuffix(s, "]") {
				host = s[1 : len(s)-1]
			} else {
				return "", fmt.Errorf("invalid IPv6 address %q: %w", raw, err)
			}
		} else {
			host = h
			portStr = p
		}
	} else {
		colonCount := strings.Count(s, ":")
		switch colonCount {
		case 0:
			host = s
		case 1:
			h, p, err := net.SplitHostPort(s)
			if err != nil {
				return "", fmt.Errorf("invalid address %q: %w", raw, err)
			}
			host = h
			portStr = p
		default:
			// Нескобочный IPv6 без порта (например "::1").
			if addr, err := netip.ParseAddr(s); err == nil {
				host = addr.Unmap().String()
			} else {
				return "", fmt.Errorf("invalid address %q", raw)
			}
		}
	}

	host = strings.TrimRight(strings.ToLower(strings.TrimSpace(host)), ".")
	if host == "" {
		return "", fmt.Errorf("empty host in address %q", raw)
	}
	if addr, err := netip.ParseAddr(host); err == nil {
		host = addr.Unmap().String()
	}

	port := DefaultPort
	if portStr != "" {
		p, err := strconv.Atoi(portStr)
		if err != nil || p < 1 || p > 65535 {
			return "", fmt.Errorf("invalid port %q in address %q", portStr, raw)
		}
		port = p
	}

	return net.JoinHostPort(host, strconv.Itoa(port)), nil
}
