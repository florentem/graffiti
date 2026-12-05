package config

import (
	"bytes"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"unicode"
	"unicode/utf8"
)

// Normalized возвращает копию анкеты с обрезанными пробельными отступами по краям.
func (r NodeRegistration) Normalized() NodeRegistration {
	return NodeRegistration{
		NodeName: strings.TrimSpace(r.NodeName),
		Contact:  strings.TrimSpace(r.Contact),
		Purpose:  strings.TrimSpace(r.Purpose),
		Audience: strings.TrimSpace(r.Audience),
	}
}

// IsEmpty возвращает true, если все поля анкеты не заполнены.
func (r NodeRegistration) IsEmpty() bool {
	n := r.Normalized()
	return n.NodeName == "" && n.Contact == "" && n.Purpose == "" && n.Audience == ""
}

// Validate проверяет корректность и допустимую длину всех полей анкеты узла.
func (r NodeRegistration) Validate() (NodeRegistration, error) {
	n := r.Normalized()
	if err := validateTextField("node_name", n.NodeName, 2, 48, false); err != nil {
		return NodeRegistration{}, err
	}
	if err := validateTextField("contact", n.Contact, 2, 128, false); err != nil {
		return NodeRegistration{}, err
	}
	if err := validateTextField("purpose", n.Purpose, 3, 500, true); err != nil {
		return NodeRegistration{}, err
	}
	if err := validateTextField("audience", n.Audience, 3, 500, true); err != nil {
		return NodeRegistration{}, err
	}
	return n, nil
}

// Hash вычисляет детерминированный SHA-256 хэш анкеты для защиты от повторных пустых отправок.
func (r NodeRegistration) Hash() string {
	n := r.Normalized()
	h := sha256.New()
	writeLenPrefixed(h, n.NodeName)
	writeLenPrefixed(h, n.Contact)
	writeLenPrefixed(h, n.Purpose)
	writeLenPrefixed(h, n.Audience)
	return hex.EncodeToString(h.Sum(nil))
}

// ShortHash возвращает короткий 12-символьный префикс SHA-256 хэша анкеты для подтверждения approve.
func (r NodeRegistration) ShortHash() string {
	h := r.Hash()
	if len(h) > 12 {
		return h[:12]
	}
	return h
}

func writeLenPrefixed(h interface{ Write([]byte) (int, error) }, s string) {
	var buf [4]byte
	binary.BigEndian.PutUint32(buf[:], uint32(len(s)))
	_, _ = h.Write(buf[:])
	_, _ = h.Write([]byte(s))
}

func validateTextField(name, value string, minRunes, maxRunes int, allowNewlines bool) error {
	if !utf8.ValidString(value) {
		return fmt.Errorf("%s must be valid UTF-8", name)
	}
	cnt := utf8.RuneCountInString(value)
	if cnt < minRunes || cnt > maxRunes {
		return fmt.Errorf("%s length must be between %d and %d characters (got %d)", name, minRunes, maxRunes, cnt)
	}
	for _, r := range value {
		if r == '\n' || r == '\r' || r == '\t' {
			if !allowNewlines {
				return fmt.Errorf("%s cannot contain newlines or tabs", name)
			}
			continue
		}
		if r == '§' || isForbiddenFormatRune(r) || unicode.IsControl(r) {
			return fmt.Errorf("%s contains forbidden control or formatting characters", name)
		}
	}
	return nil
}

func isForbiddenFormatRune(r rune) bool {
	if r == 0x061C || r == 0xFEFF {
		return true
	}
	if r >= 0x200B && r <= 0x200F {
		return true
	}
	if r >= 0x202A && r <= 0x202E {
		return true
	}
	if r >= 0x2066 && r <= 0x2069 {
		return true
	}
	return false
}

// SanitizeDisplayText удаляет §-коды и bidi/управляющие символы из отображаемого текста.
func SanitizeDisplayText(s string) string {
	var b strings.Builder
	b.Grow(len(s))
	skipNext := false
	for _, r := range s {
		if skipNext {
			skipNext = false
			continue
		}
		if r == '§' {
			skipNext = true
			continue
		}
		if isForbiddenFormatRune(r) || unicode.IsControl(r) {
			continue
		}
		b.WriteRune(r)
	}
	return strings.TrimSpace(b.String())
}

// ReloadRegistration перечитывает секцию registration из config.json и переменных окружения без остановки узла.
func ReloadRegistration(cfg *Config, configPath string) (NodeRegistration, error) {
	if cfg == nil {
		return NodeRegistration{}, errors.New("nil config")
	}
	path := configPath
	if strings.TrimSpace(path) == "" {
		if envPath := strings.TrimSpace(os.Getenv("GRAFFITI_CONFIG_PATH")); envPath != "" {
			path = envPath
		} else {
			path = filepath.Join(cfg.DataDir, "config.json")
		}
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		return cfg.Registration.Normalized(), err
	}
	raw = bytes.TrimPrefix(raw, []byte{0xEF, 0xBB, 0xBF})
	var parsed Config
	if err := json.Unmarshal(raw, &parsed); err != nil {
		return NodeRegistration{}, fmt.Errorf("parse %s: %w", path, err)
	}
	reg := parsed.Registration
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_NODE_NAME")); v != "" {
		reg.NodeName = v
	}
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_NODE_CONTACT")); v != "" {
		reg.Contact = v
	}
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_NODE_PURPOSE")); v != "" {
		reg.Purpose = v
	}
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_NODE_AUDIENCE")); v != "" {
		reg.Audience = v
	}
	return reg.Normalized(), nil
}
