package ws_test

import (
	"bytes"
	"compress/zlib"
	"context"
	"encoding/binary"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/coder/websocket"

	"graffiti-server/internal/auth"
	"graffiti-server/internal/config"
	"graffiti-server/internal/console"
	"graffiti-server/internal/e2e"
	"graffiti-server/internal/logging"
	"graffiti-server/internal/mirrors"
	"graffiti-server/internal/mojang"
	"graffiti-server/internal/protocol"
	"graffiti-server/internal/storage"
	"graffiti-server/internal/ws"
)

type mockMojang struct {
	mu     sync.Mutex
	users  map[string]string // lower(name) -> 32-char hex uuid
	joined map[string]string // serverID -> username
}

func newMockMojang() *mockMojang {
	return &mockMojang{
		users: map[string]string{
			"alex":   "11111111111111111111111111111111",
			"steve":  "22222222222222222222222222222222",
			"pirate": "33333333333333333333333333333333",
		},
		joined: make(map[string]string),
	}
}

func (m *mockMojang) handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("/users/profiles/minecraft/", func(w http.ResponseWriter, r *http.Request) {
		name := strings.TrimPrefix(r.URL.Path, "/users/profiles/minecraft/")
		m.mu.Lock()
		id, ok := m.users[strings.ToLower(name)]
		m.mu.Unlock()
		if !ok {
			w.WriteHeader(http.StatusNoContent)
			return
		}
		_ = json.NewEncoder(w).Encode(map[string]string{"id": id, "name": name})
	})
	mux.HandleFunc("/session/minecraft/hasJoined", func(w http.ResponseWriter, r *http.Request) {
		username := r.URL.Query().Get("username")
		serverID := r.URL.Query().Get("serverId")
		m.mu.Lock()
		joinedName, ok := m.joined[serverID]
		id := m.users[strings.ToLower(username)]
		m.mu.Unlock()
		if !ok || !strings.EqualFold(joinedName, username) || id == "" {
			w.WriteHeader(http.StatusNoContent)
			return
		}
		_ = json.NewEncoder(w).Encode(map[string]string{"id": id, "name": username})
	})
	return mux
}

func (m *mockMojang) joinServer(username, serverID string) {
	m.mu.Lock()
	m.joined[serverID] = username
	m.mu.Unlock()
}

func encodeTestPayload(fn func(b *bytes.Buffer)) []byte {
	var b bytes.Buffer
	fn(&b)
	return b.Bytes()
}

func writeStr(b *bytes.Buffer, s string) {
	_ = binary.Write(b, binary.BigEndian, uint16(len(s)))
	b.WriteString(s)
}

func readStr(r *bytes.Reader) string {
	var l uint16
	_ = binary.Read(r, binary.BigEndian, &l)
	buf := make([]byte, l)
	_, _ = r.Read(buf)
	return string(buf)
}

func makeZlibLayer() []byte {
	raw := make([]byte, 16*16*4)
	for i := 0; i < len(raw); i += 4 {
		// FIRE HIGH (255, 0, 0).
		raw[i] = 255
		raw[i+3] = 255
	}
	var b bytes.Buffer
	zw := zlib.NewWriter(&b)
	_, _ = zw.Write(raw)
	_ = zw.Close()
	return b.Bytes()
}

type e2eTestConn struct {
	raw  *websocket.Conn
	sess *e2e.Session
}

func (c *e2eTestConn) Write(ctx context.Context, msgType websocket.MessageType, plainFrame []byte) error {
	seq, ct, err := c.sess.Seal(plainFrame)
	if err != nil {
		return err
	}
	return c.raw.Write(ctx, msgType, protocol.EncodeEncrypted(0, seq, ct))
}

func (c *e2eTestConn) CloseNow() error {
	return c.raw.CloseNow()
}

func dialE2E(t *testing.T, ctx context.Context, wsURL, roomCode string) *e2eTestConn {
	t.Helper()
	conn, _, err := websocket.Dial(ctx, wsURL, &websocket.DialOptions{Subprotocols: []string{"graffiti.v1"}})
	if err != nil {
		t.Fatalf("Dial %s: %v", wsURL, err)
	}
	ci, err := e2e.NewClientInitiator(roomCode)
	if err != nil {
		t.Fatalf("NewClientInitiator: %v", err)
	}
	initFrame := protocol.EncodeE2EInit(1, protocol.E2EInitMsg{
		RoomCode:   roomCode,
		MinVersion: protocol.ProtocolMinVersion,
		MaxVersion: protocol.ProtocolVersion,
	})
	_ = initFrame // build via ci keys below
	initPayload := encodeTestPayload(func(b *bytes.Buffer) {
		b.Write(ci.ClientEcdhPub)
		b.Write(ci.ClientRandom)
		writeStr(b, roomCode)
		_ = binary.Write(b, binary.BigEndian, protocol.ProtocolMinVersion)
		_ = binary.Write(b, binary.BigEndian, protocol.ProtocolVersion)
	})
	if err := conn.Write(ctx, websocket.MessageBinary, protocol.EncodeFrame(protocol.MsgE2EInit, 1, initPayload)); err != nil {
		t.Fatalf("send E2EInit: %v", err)
	}
	_, rawResp, err := conn.Read(ctx)
	if err != nil {
		t.Fatalf("read E2EResponse: %v", err)
	}
	rf, err := protocol.DecodeFrame(rawResp)
	if err != nil || rf.Type != protocol.MsgE2EResponse || len(rf.Payload) != 32+32+16+64+6 {
		t.Fatalf("expected MsgE2EResponse, got %+v err=%v", rf, err)
	}
	nodePub := rf.Payload[0:32]
	srvEcdh := rf.Payload[32:64]
	srvRnd := rf.Payload[64:80]
	sig := rf.Payload[80:144]
	sess, err := ci.Complete(nodePub, srvEcdh, srvRnd, sig, rf.Version)
	if err != nil {
		t.Fatalf("ci.Complete: %v", err)
	}
	return &e2eTestConn{raw: conn, sess: sess}
}

func testHelloPayload() []byte {
	return encodeTestPayload(func(b *bytes.Buffer) {
		writeStr(b, "0.1.0-test")
		_ = binary.Write(b, binary.BigEndian, protocol.ProtocolMinVersion)
		_ = binary.Write(b, binary.BigEndian, protocol.ProtocolVersion)
	})
}

func readFrame(t *testing.T, ctx context.Context, conn *e2eTestConn) protocol.Frame {
	t.Helper()
	_, data, err := conn.raw.Read(ctx)
	if err != nil {
		t.Fatalf("conn.Read: %v", err)
	}
	outer, err := protocol.DecodeFrame(data)
	if err != nil {
		t.Fatalf("DecodeFrame outer: %v", err)
	}
	if outer.Type != protocol.MsgEncrypted {
		t.Fatalf("expected MsgEncrypted, got type %d", outer.Type)
	}
	enc, err := protocol.DecodeEncrypted(outer.Payload)
	if err != nil {
		t.Fatalf("DecodeEncrypted: %v", err)
	}
	plain, err := conn.sess.Open(enc.Seq, enc.Ciphertext)
	if err != nil {
		t.Fatalf("sess.Open: %v", err)
	}
	f, err := protocol.DecodeFrame(plain)
	if err != nil {
		t.Fatalf("DecodeFrame inner: %v", err)
	}
	return f
}

func authPlayer(t *testing.T, ctx context.Context, wsURL string, mj *mockMojang, username string) (*e2eTestConn, [16]byte, string, bool) {
	t.Helper()
	conn := dialE2E(t, ctx, wsURL, "")

	helloPayload := testHelloPayload()
	if err := conn.Write(ctx, websocket.MessageBinary, protocol.EncodeFrame(protocol.MsgHello, 1, helloPayload)); err != nil {
		t.Fatalf("send Hello: %v", err)
	}
	chFrame := readFrame(t, ctx, conn)
	if chFrame.Type != protocol.MsgAuthChallenge {
		t.Fatalf("ожидался MsgAuthChallenge, получен %d", chFrame.Type)
	}
	rd := bytes.NewReader(chFrame.Payload)
	serverID := readStr(rd)

	mj.joinServer(username, serverID)

	authPayload := encodeTestPayload(func(b *bytes.Buffer) {
		b.WriteByte(protocol.AuthModeMojang)
		writeStr(b, username)
	})
	if err := conn.Write(ctx, websocket.MessageBinary, protocol.EncodeFrame(protocol.MsgAuth, 2, authPayload)); err != nil {
		t.Fatalf("send Auth: %v", err)
	}
	ack := readFrame(t, ctx, conn)
	if ack.Type != protocol.MsgAuthAck {
		t.Fatalf("ожидался MsgAuthAck, получен %d (%s)", ack.Type, string(ack.Payload))
	}
	ackRd := bytes.NewReader(ack.Payload)
	var uuidBytes [16]byte
	_, _ = ackRd.Read(uuidBytes[:])
	_ = readStr(ackRd)
	token := readStr(ackRd)
	var exp, maxExp int64
	_ = binary.Read(ackRd, binary.BigEndian, &exp)
	_ = binary.Read(ackRd, binary.BigEndian, &maxExp)
	adminFlag, err := ackRd.ReadByte()
	if err != nil {
		t.Fatalf("read IsAdmin byte: %v", err)
	}
	return conn, uuidBytes, token, adminFlag != 0
}

func TestEndToEndAuthContextSyncAndRevoke(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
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
	cfg.ListenAddr = "127.0.0.1:0"

	log := logging.NewLogger("error")
	st, err := storage.Open(ctx, cfg.DBPath)
	if err != nil {
		t.Fatalf("storage.Open: %v", err)
	}
	defer func() { _ = st.Close() }()

	wl, err := auth.NewWhitelistStore(cfg.WhitelistPath)
	if err != nil {
		t.Fatalf("whitelist: %v", err)
	}
	admins, err := auth.NewAdminStore(cfg.AdminsPath)
	if err != nil {
		t.Fatalf("admins: %v", err)
	}
	mr, err := mirrors.NewStore(cfg.MirrorsPath)
	if err != nil {
		t.Fatalf("mirrors: %v", err)
	}
	sess := auth.NewSessionStore(30*time.Minute, 12*time.Hour)
	mjClient := mojang.NewClient(cfg.MojangSessionBaseURL, cfg.MojangAPIBaseURL, time.Minute)
	hub := ws.NewHub(&cfg, log, st, wl, admins, sess, mr, mjClient)

	exec := console.NewExecutor(wl, admins, mr, st, mjClient, hub, func() {})
	if _, err := exec.Execute(ctx, []string{"whitelist", "add", "Alex"}); err != nil {
		t.Fatalf("whitelist add Alex: %v", err)
	}
	if _, err := exec.Execute(ctx, []string{"whitelist", "add", "Steve"}); err != nil {
		t.Fatalf("whitelist add Steve: %v", err)
	}
	// admin add на не-вайтлистованного Pirate не добавляет его в whitelist и не падает.
	if _, err := exec.Execute(ctx, []string{"admin", "add", "Pirate"}); err != nil {
		t.Fatalf("admin add Pirate: %v", err)
	}
	if _, inWL := wl.IsAllowed("33333333-3333-3333-3333-333333333333"); inWL {
		t.Fatal("admin add Pirate не должен добавлять Pirate в whitelist")
	}
	if _, err := exec.Execute(ctx, []string{"mirror", "add", "--server", "pepeland", "--ip", "play.pepeland.net"}); err != nil {
		t.Fatalf("mirror add: %v", err)
	}

	// Запускаем httptest поверх обработчика Hub через внутренний WS-маршрут.
	// Проверяем через реальный http.Server с портом.
	if err := hub.Start(); err != nil {
		t.Fatalf("hub.Start: %v", err)
	}
	defer func() { _ = hub.Shutdown(context.Background()) }()

	// Переопределяем на детерминированный тестовый сервер через отдельный порт не нужно:
	// возьмём реальный свободный порт заранее, чтобы знать адрес.
	_ = hub.Shutdown(context.Background())

	cfg.ListenAddr = "127.0.0.1:18923"
	hub = ws.NewHub(&cfg, log, st, wl, admins, sess, mr, mjClient)
	if err := hub.Start(); err != nil {
		t.Fatalf("hub.Start fixed port: %v", err)
	}
	defer func() { _ = hub.Shutdown(context.Background()) }()
	exec = console.NewExecutor(wl, admins, mr, st, mjClient, hub, func() {})

	wsURL := "ws://127.0.0.1:18923/ws"

	// 1. Пират / игрок не из whitelist не проходит.
	pirateConn := dialE2E(t, ctx, wsURL, "")
	_ = pirateConn.Write(ctx, websocket.MessageBinary, protocol.EncodeFrame(protocol.MsgHello, 1, testHelloPayload()))
	pCh := readFrame(t, ctx, pirateConn)
	rd := bytes.NewReader(pCh.Payload)
	pSrvID := readStr(rd)
	mj.joinServer("Pirate", pSrvID)
	_ = pirateConn.Write(ctx, websocket.MessageBinary, protocol.EncodeFrame(protocol.MsgAuth, 2,
		encodeTestPayload(func(b *bytes.Buffer) {
			b.WriteByte(protocol.AuthModeMojang)
			writeStr(b, "Pirate")
		})))
	pErr := readFrame(t, ctx, pirateConn)
	if pErr.Type != protocol.MsgError {
		t.Fatalf("не-whitelist игрок должен получить MsgError, получено %d", pErr.Type)
	}
	_ = pirateConn.CloseNow()

	// 2. Alex и Steve подключаются и выбирают контекст мира.
	alexConn, alexUUID, alexToken, alexAdmin := authPlayer(t, ctx, wsURL, mj, "Alex")
	defer func() { _ = alexConn.CloseNow() }()
	if alexAdmin {
		t.Fatal("Alex не должен быть администратором по умолчанию")
	}

	// Позднее добавление Pirate в whitelist -> подключается сразу с правами админа!
	if _, err := exec.Execute(ctx, []string{"whitelist", "add", "Pirate"}); err != nil {
		t.Fatalf("whitelist add Pirate: %v", err)
	}
	pirateAdminConn, _, _, pirateIsAdmin := authPlayer(t, ctx, wsURL, mj, "Pirate")
	if !pirateIsAdmin {
		t.Fatal("Pirate должен войти уже администратором из отложенного списка admins.json")
	}
	_ = pirateAdminConn.CloseNow()

	// Проверка реконнекта по токену сессии (для Alex).
	reconn := dialE2E(t, ctx, wsURL, "")
	_ = reconn.Write(ctx, websocket.MessageBinary, protocol.EncodeFrame(protocol.MsgHello, 1, testHelloPayload()))
	_ = readFrame(t, ctx, reconn)
	_ = reconn.Write(ctx, websocket.MessageBinary, protocol.EncodeFrame(protocol.MsgAuth, 2,
		encodeTestPayload(func(b *bytes.Buffer) {
			b.WriteByte(protocol.AuthModeToken)
			b.Write(alexUUID[:])
			writeStr(b, alexToken)
		})))
	reAck := readFrame(t, ctx, reconn)
	if reAck.Type != protocol.MsgAuthAck {
		t.Fatalf("реконнект по токену должен вернуть AuthAck, получено %d", reAck.Type)
	}
	_ = reconn.CloseNow()

	steveConn, _, _, steveAdmin := authPlayer(t, ctx, wsURL, mj, "Steve")
	defer func() { _ = steveConn.CloseNow() }()
	if steveAdmin {
		t.Fatal("Steve не должен быть администратором")
	}

	// Оба ставят WorldContext (Play.Pepeland.NET. нормализуется в play.pepeland.net:25565).
	sendWorldCtx := func(conn *e2eTestConn, addr, dim string, seed int64) int64 {
		p := encodeTestPayload(func(b *bytes.Buffer) {
			writeStr(b, addr)
			writeStr(b, dim)
			writeStr(b, dim)
			_ = binary.Write(b, binary.BigEndian, seed)
			writeStr(b, "")
			b.WriteByte(1)
			_ = binary.Write(b, binary.BigEndian, uint16(0))
		})
		if err := conn.Write(ctx, websocket.MessageBinary, protocol.EncodeFrame(protocol.MsgWorldContext, 10, p)); err != nil {
			t.Fatalf("send WorldContext: %v", err)
		}
		f := readFrame(t, ctx, conn)
		if f.Type != protocol.MsgContextAck {
			t.Fatalf("ожидался MsgContextAck, получен %d", f.Type)
		}
		r := bytes.NewReader(f.Payload)
		var srvID, bID int64
		_ = binary.Read(r, binary.BigEndian, &srvID)
		_ = readStr(r)
		_ = binary.Read(r, binary.BigEndian, &bID)
		return bID
	}

	bAlex := sendWorldCtx(alexConn, "Play.Pepeland.NET.", "minecraft:overworld", 999)
	bSteve := sendWorldCtx(steveConn, "play.pepeland.net:25565", "minecraft:overworld", 999)
	if bAlex != bSteve {
		t.Fatalf("зеркала и один бэкенд должны совпадать: alex=%d steve=%d", bAlex, bSteve)
	}

	// Подписка обоих.
	subPayload := encodeTestPayload(func(b *bytes.Buffer) {
		_ = binary.Write(b, binary.BigEndian, int32(-2))
		_ = binary.Write(b, binary.BigEndian, int32(2))
		_ = binary.Write(b, binary.BigEndian, int32(-2))
		_ = binary.Write(b, binary.BigEndian, int32(2))
	})
	_ = alexConn.Write(ctx, websocket.MessageBinary, protocol.EncodeFrame(protocol.MsgSubscribe, 11, subPayload))
	_ = steveConn.Write(ctx, websocket.MessageBinary, protocol.EncodeFrame(protocol.MsgSubscribe, 11, subPayload))
	if f := readFrame(t, ctx, alexConn); f.Type != protocol.MsgSnapshot {
		t.Fatalf("Alex ожидал Snapshot, получил %d", f.Type)
	}
	if f := readFrame(t, ctx, steveConn); f.Type != protocol.MsgSnapshot {
		t.Fatalf("Steve ожидал Snapshot, получил %d", f.Type)
	}

	// Регрессия: повторный WorldContext того же мира (например, позже пришёл ID мира от Xaero)
	// не должен снимать подписку — иначе новые рисунки к Steve не приходят до перезахода.
	if again := sendWorldCtx(steveConn, "play.pepeland.net:25565", "minecraft:overworld", 999); again != bSteve {
		t.Fatalf("повторный WorldContext сменил бэкенд: %d -> %d", bSteve, again)
	}

	// Alex рисует граффити, Steve получает UpdatePush!
	tex := makeZlibLayer()
	qv := storage.MakeUnitFaceQuadVerts(2)
	createPayload := encodeTestPayload(func(b *bytes.Buffer) {
		_ = binary.Write(b, binary.BigEndian, uint16(1))
		_ = binary.Write(b, binary.BigEndian, int32(0))
		_ = binary.Write(b, binary.BigEndian, int32(64))
		_ = binary.Write(b, binary.BigEndian, int32(0))
		_ = binary.Write(b, binary.BigEndian, uint16(7))
		b.WriteByte(2)
		b.Write(qv[:])
		b.WriteByte(storage.TexelFormatRGBA8BinaryAlpha)
		_ = binary.Write(b, binary.BigEndian, uint16(16))
		_ = binary.Write(b, binary.BigEndian, uint16(16))
		_ = binary.Write(b, binary.BigEndian, int64(1234567))
		_ = binary.Write(b, binary.BigEndian, uint32(len(tex)))
		b.Write(tex)
	})
	_ = alexConn.Write(ctx, websocket.MessageBinary, protocol.EncodeFrame(protocol.MsgCreate, 12, createPayload))
	cAck := readFrame(t, ctx, alexConn)
	if cAck.Type != protocol.MsgCreateAck {
		t.Fatalf("Alex ожидал CreateAck, получил %d", cAck.Type)
	}
	var createdDrawingID int64
	_ = binary.Read(bytes.NewReader(cAck.Payload), binary.BigEndian, &createdDrawingID)

	aPush := readFrame(t, ctx, alexConn)
	if aPush.Type != protocol.MsgUpdatePush {
		t.Fatalf("Alex ожидал UpdatePush, получил %d", aPush.Type)
	}
	sPush := readFrame(t, ctx, steveConn)
	if sPush.Type != protocol.MsgUpdatePush {
		t.Fatalf("Steve ожидал UpdatePush, получил %d", sPush.Type)
	}

	// Non-admin Steve cannot delete Alex's drawing via MsgDelete.
	delPayload := encodeTestPayload(func(b *bytes.Buffer) {
		_ = binary.Write(b, binary.BigEndian, createdDrawingID)
	})
	_ = steveConn.Write(ctx, websocket.MessageBinary, protocol.EncodeFrame(protocol.MsgDelete, 13, delPayload))
	forbiddenErr := readFrame(t, ctx, steveConn)
	if forbiddenErr.Type != protocol.MsgError {
		t.Fatalf("non-admin Steve must receive MsgError deleting Alex's drawing, got %d", forbiddenErr.Type)
	}
	if code, _ := decodeErrorFrame(t, forbiddenErr); code != protocol.ErrForbidden {
		t.Fatalf("expected ErrForbidden for non-admin deleting another player's drawing, got %d", code)
	}

	// Non-admin Alex CAN self-delete their own drawing -> Alex gets DeleteAck + DeletePush, Steve gets DeletePush.
	_ = alexConn.Write(ctx, websocket.MessageBinary, protocol.EncodeFrame(protocol.MsgDelete, 14, delPayload))
	selfDelAck := readFrame(t, ctx, alexConn)
	if selfDelAck.Type != protocol.MsgDeleteAck {
		t.Fatalf("Alex expected DeleteAck on self-delete, got %d", selfDelAck.Type)
	}
	aSelfDelPush := readFrame(t, ctx, alexConn)
	if aSelfDelPush.Type != protocol.MsgDeletePush {
		t.Fatalf("Alex expected DeletePush on self-delete, got %d", aSelfDelPush.Type)
	}
	sSelfDelPush := readFrame(t, ctx, steveConn)
	if sSelfDelPush.Type != protocol.MsgDeletePush {
		t.Fatalf("Steve expected DeletePush when Alex self-deleted, got %d", sSelfDelPush.Type)
	}

	// Alex creates a second drawing for the admin-delete check.
	_ = alexConn.Write(ctx, websocket.MessageBinary, protocol.EncodeFrame(protocol.MsgCreate, 15, createPayload))
	cAck2 := readFrame(t, ctx, alexConn)
	if cAck2.Type != protocol.MsgCreateAck {
		t.Fatalf("Alex expected second CreateAck, got %d", cAck2.Type)
	}
	var secondDrawingID int64
	_ = binary.Read(bytes.NewReader(cAck2.Payload), binary.BigEndian, &secondDrawingID)
	_ = readFrame(t, ctx, alexConn)  // UpdatePush
	_ = readFrame(t, ctx, steveConn) // UpdatePush

	// Выдаём Steve права администратора вживую -> Steve получает MsgRoleUpdate{IsAdmin: true} без перезахода.
	if _, err := exec.Execute(ctx, []string{"admin", "add", "Steve"}); err != nil {
		t.Fatalf("admin add Steve: %v", err)
	}
	roleUp := readFrame(t, ctx, steveConn)
	if roleUp.Type != protocol.MsgRoleUpdate || len(roleUp.Payload) != 1 || roleUp.Payload[0] != 1 {
		t.Fatalf("Steve ожидал MsgRoleUpdate(true), получил type=%d payload=%v", roleUp.Type, roleUp.Payload)
	}

	// Steve-админ удаляет рисунок Alex -> Steve получает DeleteAck и DeletePush, Alex получает DeletePush.
	delPayload2 := encodeTestPayload(func(b *bytes.Buffer) {
		_ = binary.Write(b, binary.BigEndian, secondDrawingID)
	})
	_ = steveConn.Write(ctx, websocket.MessageBinary, protocol.EncodeFrame(protocol.MsgDelete, 16, delPayload2))
	delAck := readFrame(t, ctx, steveConn)
	if delAck.Type != protocol.MsgDeleteAck {
		t.Fatalf("Steve ожидал DeleteAck, получил %d", delAck.Type)
	}
	sDelPush := readFrame(t, ctx, steveConn)
	if sDelPush.Type != protocol.MsgDeletePush {
		t.Fatalf("Steve ожидал DeletePush, получил %d", sDelPush.Type)
	}
	aDelPush := readFrame(t, ctx, alexConn)
	if aDelPush.Type != protocol.MsgDeletePush {
		t.Fatalf("Alex ожидал DeletePush, получил %d", aDelPush.Type)
	}

	// Снятие прав администратора со Steve НЕ кикает его с сервера, а шлёт MsgRoleUpdate(false).
	if _, err := exec.Execute(ctx, []string{"admin", "remove", "Steve"}); err != nil {
		t.Fatalf("admin remove Steve: %v", err)
	}
	roleDown := readFrame(t, ctx, steveConn)
	if roleDown.Type != protocol.MsgRoleUpdate || len(roleDown.Payload) != 1 || roleDown.Payload[0] != 0 {
		t.Fatalf("Steve ожидал MsgRoleUpdate(false), получил type=%d payload=%v", roleDown.Type, roleDown.Payload)
	}

	// Удаление Steve из whitelist разрывает его активную сессию без рестарта сервера.
	if _, err := exec.Execute(ctx, []string{"whitelist", "remove", "Steve"}); err != nil {
		t.Fatalf("whitelist remove Steve: %v", err)
	}
	kickFrame := readFrame(t, ctx, steveConn)
	if kickFrame.Type != protocol.MsgError {
		t.Fatalf("Steve должен был получить MsgError перед разрывом, получил %d", kickFrame.Type)
	}
}
