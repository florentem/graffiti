package ws

import (
	"context"
	"errors"
	"fmt"
	"os"
	"sort"
	"strings"

	"graffiti-server/internal/mojang"
	"graffiti-server/internal/protocol"
)

func isStrictMinecraftUsername(name string) bool {
	if len(name) < 1 || len(name) > 16 {
		return false
	}
	for i := 0; i < len(name); i++ {
		ch := name[i]
		isAlphaNum := (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9')
		if !isAlphaNum && ch != '_' {
			return false
		}
	}
	return true
}

func (c *Client) authorizeAdmin(reqID uint32, forbiddenMsg string) (string, bool) {
	c.mu.RLock()
	uuidStr := c.uuidStr
	username := c.username
	c.mu.RUnlock()

	if c.hub.admins == nil || !c.hub.admins.IsAdmin(uuidStr) {
		c.sendError(reqID, protocol.ErrForbidden, forbiddenMsg)
		return "", false
	}
	return username, true
}

func (c *Client) handleWhitelist(ctx context.Context, frame protocol.Frame) {
	if !c.whitelistRL.Allow() {
		c.sendError(frame.RequestID, protocol.ErrRateLimited, "too many whitelist requests (rate limit)")
		return
	}

	msg, err := protocol.DecodeWhitelist(frame.Payload)
	if err != nil {
		c.sendError(frame.RequestID, protocol.ErrBadProtocol, err.Error())
		return
	}

	adminName, ok := c.authorizeAdmin(frame.RequestID, "permission denied: managing whitelist requires admin privileges")
	if !ok {
		return
	}
	if c.hub.whitelist == nil {
		c.sendError(frame.RequestID, protocol.ErrInternal, "whitelist store is unavailable")
		return
	}

	switch msg.Action {
	case protocol.AdminActionAdd:
		c.handleWhitelistAdd(ctx, frame.RequestID, adminName, msg.TargetName)
	case protocol.AdminActionRemove:
		c.handleWhitelistRemove(frame.RequestID, adminName, msg.TargetName)
	case protocol.AdminActionList:
		c.handleWhitelistList(frame.RequestID)
	default:
		c.sendError(frame.RequestID, protocol.ErrInvalidPayload, fmt.Sprintf("unsupported whitelist action: %d", msg.Action))
	}
}

func (c *Client) handleWhitelistAdd(ctx context.Context, reqID uint32, adminName, rawTarget string) {
	target := strings.TrimSpace(rawTarget)
	if !isStrictMinecraftUsername(target) {
		c.sendError(reqID, protocol.ErrInvalidPayload, "invalid Minecraft username")
		return
	}
	if c.hub.mojang == nil {
		c.sendError(reqID, protocol.ErrInternal, "Mojang lookup client is unavailable")
		return
	}

	lookupCtx, cancel := context.WithTimeout(ctx, mojangVerifyTimeout)
	defer cancel()

	prof, err := c.hub.mojang.LookupUUID(lookupCtx, target)
	if err != nil {
		if errors.Is(err, mojang.ErrNotFound) {
			c.sendError(reqID, protocol.ErrNotFound, fmt.Sprintf("player %q not found in Mojang", target))
			return
		}
		c.hub.log.Warn("admin whitelist Mojang lookup failed", "admin", adminName, "target", target, "err", err)
		c.sendError(reqID, protocol.ErrInternal, "failed to verify player profile with Mojang")
		return
	}

	entry, added, err := c.hub.whitelist.Add(prof.UUID, prof.Name)
	if err != nil {
		c.hub.log.Error("admin whitelist add failed", "admin", adminName, "target", prof.Name, "err", err)
		c.sendError(reqID, protocol.ErrInternal, "failed to update whitelist")
		return
	}

	c.hub.log.Info("admin whitelist add",
		"admin", adminName,
		"target", entry.Name,
		"uuid", entry.UUID,
		"added", added,
	)

	c.enqueue(protocol.EncodeWhitelistAck(reqID, protocol.WhitelistAckMsg{
		Action:     protocol.AdminActionAdd,
		Changed:    added,
		TargetUUID: prof.UUIDByte,
		TargetName: entry.Name,
	}))
}

func (c *Client) handleWhitelistRemove(reqID uint32, adminName, rawTarget string) {
	target := strings.TrimSpace(rawTarget)
	if target == "" {
		c.sendError(reqID, protocol.ErrInvalidPayload, "invalid Minecraft username")
		return
	}

	entry, removed, err := c.hub.whitelist.RemoveByName(target)
	if err != nil {
		c.hub.log.Error("admin whitelist remove failed", "admin", adminName, "target", target, "err", err)
		c.sendError(reqID, protocol.ErrInternal, "failed to update whitelist")
		return
	}
	if !removed {
		c.sendError(reqID, protocol.ErrNotFound, fmt.Sprintf("player %q not found in whitelist", target))
		return
	}

	_, uuidBytes, err := mojang.FormatUUID(entry.UUID)
	if err != nil {
		c.hub.log.Error("admin whitelist remove invalid stored UUID", "uuid", entry.UUID, "err", err)
		c.sendError(reqID, protocol.ErrInternal, "failed to parse removed player UUID")
		return
	}

	c.hub.log.Info("admin whitelist remove",
		"admin", adminName,
		"target", entry.Name,
		"uuid", entry.UUID,
	)

	// Send ack before closing if the admin happened to remove themselves.
	kicked := uint32(0)
	if entry.UUID != c.authenticatedUUID() {
		kicked = uint32(c.hub.KickUUID(entry.UUID, "removed from whitelist"))
		c.enqueue(protocol.EncodeWhitelistAck(reqID, protocol.WhitelistAckMsg{
			Action:        protocol.AdminActionRemove,
			Changed:       true,
			TargetUUID:    uuidBytes,
			TargetName:    entry.Name,
			KickedClients: kicked,
		}))
		return
	}

	c.enqueue(protocol.EncodeWhitelistAck(reqID, protocol.WhitelistAckMsg{
		Action:        protocol.AdminActionRemove,
		Changed:       true,
		TargetUUID:    uuidBytes,
		TargetName:    entry.Name,
		KickedClients: 1,
	}))
	_ = c.hub.KickUUID(entry.UUID, "removed from whitelist")
}

func (c *Client) handleWhitelistList(reqID uint32) {
	entries := c.hub.whitelist.List()
	wire := make([]protocol.WhitelistEntryWire, 0, len(entries))
	for _, entry := range entries {
		_, uuidBytes, err := mojang.FormatUUID(entry.UUID)
		if err != nil {
			continue
		}
		wire = append(wire, protocol.WhitelistEntryWire{
			UUID: uuidBytes,
			Name: entry.Name,
		})
	}
	c.enqueueBoundedAck(reqID, "whitelist list", protocol.EncodeWhitelistAck(reqID, protocol.WhitelistAckMsg{
		Action:  protocol.AdminActionList,
		Entries: wire,
	}))
}

func (c *Client) handleMirror(frame protocol.Frame) {
	if !c.mirrorRL.Allow() {
		c.sendError(frame.RequestID, protocol.ErrRateLimited, "too many mirror requests (rate limit)")
		return
	}

	msg, err := protocol.DecodeMirror(frame.Payload)
	if err != nil {
		c.sendError(frame.RequestID, protocol.ErrBadProtocol, err.Error())
		return
	}

	adminName, ok := c.authorizeAdmin(frame.RequestID, "permission denied: managing mirrors requires admin privileges")
	if !ok {
		return
	}
	if c.hub.mirrors == nil {
		c.sendError(frame.RequestID, protocol.ErrInternal, "mirror store is unavailable")
		return
	}

	switch msg.Action {
	case protocol.AdminActionAdd:
		c.handleMirrorAdd(frame.RequestID, adminName, msg.ServerName, msg.Addresses)
	case protocol.AdminActionRemove:
		c.handleMirrorRemove(frame.RequestID, adminName, msg.ServerName, msg.Addresses, msg.RemoveAll)
	case protocol.AdminActionList:
		c.handleMirrorList(frame.RequestID)
	default:
		c.sendError(frame.RequestID, protocol.ErrInvalidPayload, fmt.Sprintf("unsupported mirror action: %d", msg.Action))
	}
}

func (c *Client) handleMirrorAdd(reqID uint32, adminName, rawServer string, rawAddrs []string) {
	serverName := strings.TrimSpace(rawServer)
	if serverName == "" {
		c.sendError(reqID, protocol.ErrInvalidPayload, "server name cannot be empty")
		return
	}
	if len(rawAddrs) == 0 {
		c.sendError(reqID, protocol.ErrInvalidPayload, "no mirror addresses specified")
		return
	}

	added, err := c.hub.mirrors.Add(serverName, rawAddrs)
	if err != nil {
		code := classifyMirrorError(err)
		if code == protocol.ErrInternal {
			c.hub.log.Error("admin mirror add failed", "admin", adminName, "server", serverName, "err", err)
			c.sendError(reqID, code, "failed to save server mirrors")
			return
		}
		c.sendError(reqID, code, err.Error())
		return
	}

	c.hub.log.Info("admin mirror add",
		"admin", adminName,
		"server", serverName,
		"added", added,
	)

	c.enqueueBoundedAck(reqID, "mirror list", protocol.EncodeMirrorAck(reqID, protocol.MirrorAckMsg{
		Action:       protocol.AdminActionAdd,
		Changed:      len(added) > 0,
		TargetServer: serverName,
		Addresses:    added,
		Servers:      c.snapshotMirrorServers(),
	}))
}

func (c *Client) handleMirrorRemove(reqID uint32, adminName, rawServer string, rawAddrs []string, removeAll bool) {
	serverName := strings.TrimSpace(rawServer)
	if serverName == "" {
		c.sendError(reqID, protocol.ErrInvalidPayload, "server name cannot be empty")
		return
	}
	if !removeAll && len(rawAddrs) == 0 {
		c.sendError(reqID, protocol.ErrInvalidPayload, "no mirror addresses specified")
		return
	}

	removed, err := c.hub.mirrors.Remove(serverName, rawAddrs, removeAll)
	if err != nil {
		code := classifyMirrorError(err)
		if code == protocol.ErrInternal {
			c.hub.log.Error("admin mirror remove failed", "admin", adminName, "server", serverName, "err", err)
			c.sendError(reqID, code, "failed to save server mirrors")
			return
		}
		c.sendError(reqID, code, err.Error())
		return
	}

	invalidated := c.hub.InvalidateMirrors(removed)
	c.hub.log.Info("admin mirror remove",
		"admin", adminName,
		"server", serverName,
		"all", removeAll,
		"removed", removed,
		"invalidated_clients", invalidated,
	)

	c.enqueueBoundedAck(reqID, "mirror list", protocol.EncodeMirrorAck(reqID, protocol.MirrorAckMsg{
		Action:          protocol.AdminActionRemove,
		Changed:         len(removed) > 0,
		RemoveAll:       removeAll,
		TargetServer:    serverName,
		Addresses:       removed,
		AffectedClients: uint32(invalidated),
		Servers:         c.snapshotMirrorServers(),
	}))
}

func (c *Client) handleMirrorList(reqID uint32) {
	c.enqueueBoundedAck(reqID, "mirror list", protocol.EncodeMirrorAck(reqID, protocol.MirrorAckMsg{
		Action:  protocol.AdminActionList,
		Servers: c.snapshotMirrorServers(),
	}))
}

func (c *Client) snapshotMirrorServers() []protocol.MirrorServerWire {
	raw := c.hub.mirrors.List()
	names := make([]string, 0, len(raw))
	for name := range raw {
		names = append(names, name)
	}
	sort.Strings(names)

	out := make([]protocol.MirrorServerWire, 0, len(names))
	for _, name := range names {
		addrs := append([]string(nil), raw[name]...)
		sort.Strings(addrs)
		out = append(out, protocol.MirrorServerWire{
			Name:      name,
			Addresses: addrs,
		})
	}
	return out
}

func classifyMirrorError(err error) uint16 {
	var pathErr *os.PathError
	var linkErr *os.LinkError
	if errors.As(err, &pathErr) || errors.As(err, &linkErr) {
		return protocol.ErrInternal
	}
	msg := strings.ToLower(err.Error())
	if strings.Contains(msg, "logical server") && strings.Contains(msg, "not found") {
		return protocol.ErrNotFound
	}
	return protocol.ErrInvalidPayload
}
