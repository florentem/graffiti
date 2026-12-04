package ws_test

import (
	"bytes"
	"context"
	"encoding/binary"
	"fmt"
	"net"
	"net/http/httptest"
	"path/filepath"
	"testing"
	"time"

	"github.com/coder/websocket"

	"graffiti-server/internal/auth"
	"graffiti-server/internal/config"
	"graffiti-server/internal/console"
	"graffiti-server/internal/logging"
	"graffiti-server/internal/mirrors"
	"graffiti-server/internal/mojang"
	"graffiti-server/internal/protocol"
	"graffiti-server/internal/storage"
	"graffiti-server/internal/ws"
)

func pickFreeAddr(t *testing.T) string {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen ephemeral: %v", err)
	}
	addr := ln.Addr().String()
	_ = ln.Close()
	return addr
}

func decodeErrorFrame(t *testing.T, f protocol.Frame) (uint16, string) {
	t.Helper()
	if f.Type != protocol.MsgError {
		t.Fatalf("expected MsgError (%d), got type %d", protocol.MsgError, f.Type)
	}
	rd := bytes.NewReader(f.Payload)
	var code uint16
	if err := binary.Read(rd, binary.BigEndian, &code); err != nil {
		t.Fatalf("read error code: %v", err)
	}
	return code, readStr(rd)
}

func sendWorldContext(t *testing.T, ctx context.Context, conn *e2eTestConn, reqID uint32, rawAddr string) protocol.Frame {
	t.Helper()
	payload := encodeTestPayload(func(b *bytes.Buffer) {
		writeStr(b, rawAddr)
		writeStr(b, "minecraft:overworld")
		writeStr(b, "minecraft:overworld")
		_ = binary.Write(b, binary.BigEndian, int64(42))
		writeStr(b, "lobby-1")
		b.WriteByte(1)
		_ = binary.Write(b, binary.BigEndian, uint16(0))
	})
	if err := conn.Write(ctx, websocket.MessageBinary, protocol.EncodeFrame(protocol.MsgWorldContext, reqID, payload)); err != nil {
		t.Fatalf("send WorldContext: %v", err)
	}
	return readFrame(t, ctx, conn)
}

func TestAdminWhitelistAndMirrorCommandsOverWebSocket(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()

	mj := newMockMojang()
	mjSrv := httptest.NewServer(mj.handler())
	defer mjSrv.Close()

	dir := t.TempDir()
	cfg := config.Default()
	cfg.Mode = config.ModeStandalone
	cfg.DataDir = dir
	cfg.DBPath = filepath.Join(dir, "graffiti.db")
	cfg.WhitelistPath = filepath.Join(dir, "whitelist.json")
	cfg.AdminsPath = filepath.Join(dir, "admins.json")
	cfg.MirrorsPath = filepath.Join(dir, "mirrors.json")
	cfg.ControlSocketPath = filepath.Join(dir, "ctl.sock")
	cfg.MojangAPIBaseURL = mjSrv.URL
	cfg.MojangSessionBaseURL = mjSrv.URL
	cfg.ListenAddr = pickFreeAddr(t)

	log := logging.NewLogger("error")
	st, err := storage.Open(ctx, cfg.DBPath)
	if err != nil {
		t.Fatalf("storage.Open: %v", err)
	}
	defer func() { _ = st.Close() }()

	wl, err := auth.NewWhitelistStore(cfg.WhitelistPath)
	if err != nil {
		t.Fatalf("whitelist store: %v", err)
	}
	admins, err := auth.NewAdminStore(cfg.AdminsPath)
	if err != nil {
		t.Fatalf("admins store: %v", err)
	}
	mr, err := mirrors.NewStore(cfg.MirrorsPath)
	if err != nil {
		t.Fatalf("mirrors store: %v", err)
	}
	sess := auth.NewSessionStore(30*time.Minute, 12*time.Hour)
	mjClient := mojang.NewClient(cfg.MojangSessionBaseURL, cfg.MojangAPIBaseURL, time.Minute)
	hub := ws.NewHub(&cfg, log, st, wl, admins, sess, mr, mjClient)
	if err := hub.Start(); err != nil {
		t.Fatalf("hub.Start: %v", err)
	}
	defer func() { _ = hub.Shutdown(context.Background()) }()

	exec := console.NewExecutor(wl, admins, mr, st, mjClient, hub, func() {})
	if _, err := exec.Execute(ctx, []string{"whitelist", "add", "Pirate"}); err != nil {
		t.Fatalf("whitelist add Pirate: %v", err)
	}
	if _, err := exec.Execute(ctx, []string{"admin", "add", "Pirate"}); err != nil {
		t.Fatalf("admin add Pirate: %v", err)
	}
	if _, err := exec.Execute(ctx, []string{"whitelist", "add", "Alex"}); err != nil {
		t.Fatalf("whitelist add Alex: %v", err)
	}

	wsURL := fmt.Sprintf("ws://%s/ws", cfg.ListenAddr)

	alexConn, _, _, alexAdmin := authPlayer(t, ctx, wsURL, mj, "Alex")
	defer func() { _ = alexConn.CloseNow() }()
	if alexAdmin {
		t.Fatal("Alex should not be admin")
	}

	pirateConn, _, _, pirateAdmin := authPlayer(t, ctx, wsURL, mj, "Pirate")
	defer func() { _ = pirateConn.CloseNow() }()
	if !pirateAdmin {
		t.Fatal("Pirate should be admin")
	}

	// Non-admin must receive ErrForbidden on both whitelist and mirror actions.
	_ = alexConn.Write(ctx, websocket.MessageBinary, protocol.EncodeWhitelist(10, protocol.WhitelistMsg{
		Action:     protocol.AdminActionAdd,
		TargetName: "Steve",
	}))
	if code, _ := decodeErrorFrame(t, readFrame(t, ctx, alexConn)); code != protocol.ErrForbidden {
		t.Fatalf("expected ErrForbidden for non-admin whitelist add, got %d", code)
	}
	_ = alexConn.Write(ctx, websocket.MessageBinary, protocol.EncodeMirror(11, protocol.MirrorMsg{
		Action: protocol.AdminActionList,
	}))
	if code, _ := decodeErrorFrame(t, readFrame(t, ctx, alexConn)); code != protocol.ErrForbidden {
		t.Fatalf("expected ErrForbidden for non-admin mirror list, got %d", code)
	}

	// Admin manages mirrors BEFORE any server or WorldContext exists.
	ctxErr := sendWorldContext(t, ctx, pirateConn, 12, "play.pepeland.net")
	if code, _ := decodeErrorFrame(t, ctxErr); code != protocol.ErrUnknownServer {
		t.Fatalf("expected ErrUnknownServer before mirror add, got %d", code)
	}

	_ = pirateConn.Write(ctx, websocket.MessageBinary, protocol.EncodeMirror(13, protocol.MirrorMsg{
		Action:     protocol.AdminActionAdd,
		ServerName: "pepeland",
		Addresses:  []string{"play.pepeland.net", "mc.pepeland.net:25565"},
	}))
	mAddFrame := readFrame(t, ctx, pirateConn)
	if mAddFrame.Type != protocol.MsgMirrorAck || mAddFrame.RequestID != 13 {
		t.Fatalf("expected MsgMirrorAck, got type=%d req=%d", mAddFrame.Type, mAddFrame.RequestID)
	}
	mAddAck, err := protocol.DecodeMirrorAck(mAddFrame.Payload)
	if err != nil {
		t.Fatalf("DecodeMirrorAck add: %v", err)
	}
	if !mAddAck.Changed || mAddAck.TargetServer != "pepeland" || len(mAddAck.Addresses) != 2 || len(mAddAck.Servers) != 1 {
		t.Fatalf("unexpected mirror add ack: %+v", mAddAck)
	}

	// Re-sending WorldContext after mirror add succeeds immediately.
	ctxOK := sendWorldContext(t, ctx, pirateConn, 14, "play.pepeland.net")
	if ctxOK.Type != protocol.MsgContextAck {
		t.Fatalf("expected MsgContextAck after mirror add, got %d", ctxOK.Type)
	}

	// Duplicate/conflict mirror address returns ErrInvalidPayload.
	_ = pirateConn.Write(ctx, websocket.MessageBinary, protocol.EncodeMirror(15, protocol.MirrorMsg{
		Action:     protocol.AdminActionAdd,
		ServerName: "other",
		Addresses:  []string{"play.pepeland.net"},
	}))
	if code, _ := decodeErrorFrame(t, readFrame(t, ctx, pirateConn)); code != protocol.ErrInvalidPayload {
		t.Fatalf("expected ErrInvalidPayload on conflicting mirror address, got %d", code)
	}

	// Admin whitelist list, unknown Mojang player, valid add, idempotent re-add.
	_ = pirateConn.Write(ctx, websocket.MessageBinary, protocol.EncodeWhitelist(16, protocol.WhitelistMsg{
		Action: protocol.AdminActionList,
	}))
	wlListFrame := readFrame(t, ctx, pirateConn)
	if wlListFrame.Type != protocol.MsgWhitelistAck {
		t.Fatalf("expected MsgWhitelistAck, got %d", wlListFrame.Type)
	}
	wlListAck, err := protocol.DecodeWhitelistAck(wlListFrame.Payload)
	if err != nil {
		t.Fatalf("DecodeWhitelistAck list: %v", err)
	}
	if len(wlListAck.Entries) != 2 {
		t.Fatalf("expected 2 whitelist entries, got %+v", wlListAck.Entries)
	}

	_ = pirateConn.Write(ctx, websocket.MessageBinary, protocol.EncodeWhitelist(17, protocol.WhitelistMsg{
		Action:     protocol.AdminActionAdd,
		TargetName: "NobodyHere",
	}))
	if code, _ := decodeErrorFrame(t, readFrame(t, ctx, pirateConn)); code != protocol.ErrNotFound {
		t.Fatalf("expected ErrNotFound for missing Mojang player, got %d", code)
	}

	_ = pirateConn.Write(ctx, websocket.MessageBinary, protocol.EncodeWhitelist(18, protocol.WhitelistMsg{
		Action:     protocol.AdminActionAdd,
		TargetName: "bad name!",
	}))
	if code, _ := decodeErrorFrame(t, readFrame(t, ctx, pirateConn)); code != protocol.ErrInvalidPayload {
		t.Fatalf("expected ErrInvalidPayload for bad username, got %d", code)
	}

	_ = pirateConn.Write(ctx, websocket.MessageBinary, protocol.EncodeWhitelist(19, protocol.WhitelistMsg{
		Action:     protocol.AdminActionAdd,
		TargetName: "Steve",
	}))
	wlAddFrame := readFrame(t, ctx, pirateConn)
	wlAddAck, err := protocol.DecodeWhitelistAck(wlAddFrame.Payload)
	if err != nil {
		t.Fatalf("DecodeWhitelistAck add: %v", err)
	}
	if !wlAddAck.Changed || wlAddAck.TargetName != "Steve" {
		t.Fatalf("unexpected whitelist add ack: %+v", wlAddAck)
	}

	// Idempotent add of Steve reports Changed=false.
	_ = pirateConn.Write(ctx, websocket.MessageBinary, protocol.EncodeWhitelist(20, protocol.WhitelistMsg{
		Action:     protocol.AdminActionAdd,
		TargetName: "steve",
	}))
	wlDupAck, err := protocol.DecodeWhitelistAck(readFrame(t, ctx, pirateConn).Payload)
	if err != nil {
		t.Fatalf("DecodeWhitelistAck dup add: %v", err)
	}
	if wlDupAck.Changed || wlDupAck.TargetName != "Steve" {
		t.Fatalf("expected Changed=false on duplicate whitelist add, got %+v", wlDupAck)
	}

	// Newly added Steve connects and enters mirror mc.pepeland.net:25565.
	steveConn, _, _, _ := authPlayer(t, ctx, wsURL, mj, "Steve")
	defer func() { _ = steveConn.CloseNow() }()
	steveCtxAck := sendWorldContext(t, ctx, steveConn, 1, "mc.pepeland.net")
	if steveCtxAck.Type != protocol.MsgContextAck {
		t.Fatalf("Steve expected MsgContextAck, got %d", steveCtxAck.Type)
	}

	// Removing mc.pepeland.net invalidates Steve's active WorldContext.
	_ = pirateConn.Write(ctx, websocket.MessageBinary, protocol.EncodeMirror(21, protocol.MirrorMsg{
		Action:     protocol.AdminActionRemove,
		ServerName: "pepeland",
		Addresses:  []string{"mc.pepeland.net"},
	}))
	mRmAck, err := protocol.DecodeMirrorAck(readFrame(t, ctx, pirateConn).Payload)
	if err != nil {
		t.Fatalf("DecodeMirrorAck remove: %v", err)
	}
	if !mRmAck.Changed || mRmAck.AffectedClients != 1 || len(mRmAck.Addresses) != 1 || mRmAck.Addresses[0] != "mc.pepeland.net:25565" {
		t.Fatalf("unexpected mirror remove ack: %+v", mRmAck)
	}
	if code, _ := decodeErrorFrame(t, readFrame(t, ctx, steveConn)); code != protocol.ErrUnknownServer {
		t.Fatalf("expected Steve to get ErrUnknownServer on mirror removal, got %d", code)
	}

	// Remove remaining mirror with RemoveAll=true (invalidates Pirate's active context too).
	_ = pirateConn.Write(ctx, websocket.MessageBinary, protocol.EncodeMirror(22, protocol.MirrorMsg{
		Action:     protocol.AdminActionRemove,
		RemoveAll:  true,
		ServerName: "pepeland",
	}))
	// Pirate receives InvalidateMirrors ErrUnknownServer followed by MirrorAck.
	f1 := readFrame(t, ctx, pirateConn)
	f2 := readFrame(t, ctx, pirateConn)
	var mRmAllFrame protocol.Frame
	if f1.Type == protocol.MsgError && f2.Type == protocol.MsgMirrorAck {
		mRmAllFrame = f2
	} else if f1.Type == protocol.MsgMirrorAck && f2.Type == protocol.MsgError {
		mRmAllFrame = f1
	} else {
		t.Fatalf("expected MsgError + MsgMirrorAck, got types %d and %d", f1.Type, f2.Type)
	}
	mRmAllAck, err := protocol.DecodeMirrorAck(mRmAllFrame.Payload)
	if err != nil {
		t.Fatalf("DecodeMirrorAck remove all: %v", err)
	}
	if !mRmAllAck.Changed || !mRmAllAck.RemoveAll || len(mRmAllAck.Servers) != 0 {
		t.Fatalf("unexpected mirror remove-all ack: %+v", mRmAllAck)
	}

	_ = pirateConn.Write(ctx, websocket.MessageBinary, protocol.EncodeMirror(23, protocol.MirrorMsg{
		Action:     protocol.AdminActionRemove,
		RemoveAll:  true,
		ServerName: "pepeland",
	}))
	if code, _ := decodeErrorFrame(t, readFrame(t, ctx, pirateConn)); code != protocol.ErrNotFound {
		t.Fatalf("expected ErrNotFound removing unknown logical server, got %d", code)
	}

	// Removing Steve from whitelist disconnects his active WS session immediately.
	_ = pirateConn.Write(ctx, websocket.MessageBinary, protocol.EncodeWhitelist(24, protocol.WhitelistMsg{
		Action:     protocol.AdminActionRemove,
		TargetName: "steve",
	}))
	wlRmAck, err := protocol.DecodeWhitelistAck(readFrame(t, ctx, pirateConn).Payload)
	if err != nil {
		t.Fatalf("DecodeWhitelistAck remove: %v", err)
	}
	if !wlRmAck.Changed || wlRmAck.TargetName != "Steve" || wlRmAck.KickedClients != 1 {
		t.Fatalf("unexpected whitelist remove ack: %+v", wlRmAck)
	}
	if code, _ := decodeErrorFrame(t, readFrame(t, ctx, steveConn)); code != protocol.ErrNotWhitelisted {
		t.Fatalf("expected Steve to get ErrNotWhitelisted kick error, got %d", code)
	}

	_ = pirateConn.Write(ctx, websocket.MessageBinary, protocol.EncodeWhitelist(25, protocol.WhitelistMsg{
		Action:     protocol.AdminActionRemove,
		TargetName: "steve",
	}))
	if code, _ := decodeErrorFrame(t, readFrame(t, ctx, pirateConn)); code != protocol.ErrNotFound {
		t.Fatalf("expected ErrNotFound removing already-removed player, got %d", code)
	}
}
