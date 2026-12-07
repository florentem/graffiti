package protocol

import "graffiti-server/internal/storage"

const (
	// ProtocolMinVersion — минимальная поддерживаемая версия протокола клиент <-> сервер.
	ProtocolMinVersion uint16 = 5

	// ProtocolVersion — текущая (максимальная) версия бинарного протокола клиент <-> сервер.
	ProtocolVersion uint16 = 6

	// HeaderSize — размер фиксированного заголовка фрейма (version u16 + type u8 + flags u8 + reqID u32).
	HeaderSize = 8
)

// Типы сообщений протокола.
const (
	MsgHello             uint8 = 1
	MsgAuthChallenge     uint8 = 2
	MsgAuth              uint8 = 3
	MsgAuthAck           uint8 = 4
	MsgWorldContext      uint8 = 5
	MsgChunkFingerprints uint8 = 6
	MsgContextAck        uint8 = 7
	MsgSubscribe         uint8 = 8
	MsgSnapshot          uint8 = 9
	MsgCreate            uint8 = 10
	MsgCreateAck         uint8 = 11
	MsgUpdatePush        uint8 = 12
	MsgPing              uint8 = 13
	MsgPong              uint8 = 14
	MsgRoleUpdate        uint8 = 15
	MsgDelete            uint8 = 16
	MsgDeleteAck         uint8 = 17
	MsgDeletePush        uint8 = 18
	MsgWhitelist         uint8 = 19
	MsgWhitelistAck      uint8 = 20
	MsgMirror            uint8 = 21
	MsgMirrorAck         uint8 = 22
	// MsgEdit/MsgEditAck добавлены без смены версии заголовка: старые клиенты их не шлют, а правку
	// у всех видят как уже знакомые DeletePush + UpdatePush.
	MsgEdit    uint8 = 23
	MsgEditAck uint8 = 24
	// MsgRestore/MsgRestoreAck: журнал удалений и восстановление (тоже без смены версии заголовка).
	MsgRestore    uint8 = 25
	MsgRestoreAck uint8 = 26
	// MsgE2EInit/MsgE2EResponse/MsgEncrypted: сквозное шифрование Клиент <-> Узел (E2E).
	MsgE2EInit     uint8 = 27
	MsgE2EResponse uint8 = 28
	MsgEncrypted   uint8 = 29
	MsgError       uint8 = 255
)

// Режимы аутентификации в MsgAuth.
const (
	AuthModeMojang uint8 = 0
	AuthModeToken  uint8 = 1
)

// Коды ошибок в MsgError.
const (
	ErrBadProtocol     uint16 = 1
	ErrUnauthorized    uint16 = 2
	ErrNotWhitelisted  uint16 = 3
	ErrUnknownServer   uint16 = 4
	ErrNoWorldContext  uint16 = 5
	ErrRateLimited     uint16 = 6
	ErrLimitExceeded   uint16 = 7
	ErrInvalidPayload  uint16 = 8
	ErrInternal        uint16 = 9
	ErrForbidden       uint16 = 10
	ErrNotFound        uint16 = 11
	ErrUnknownRoomCode uint16 = 12
	ErrHostOffline     uint16 = 13
	ErrNodeBusy        uint16 = 14
)

// Frame представляет разобранный фрейм бинарного протокола.
type Frame struct {
	Version   uint16
	Type      uint8
	Flags     uint8
	RequestID uint32
	Payload   []byte
}

// HelloMsg отправляется клиентом при рукопожатии.
type HelloMsg struct {
	ClientModVersion string
	MinVersion       uint16
	MaxVersion       uint16
}

// AuthChallengeMsg отправляется сервером со случайным serverId для Mojang joinServer.
type AuthChallengeMsg struct {
	ServerID           string
	ChallengeExpiresAt int64
	NodeName           string
	ServerMinVersion   uint16
	ServerMaxVersion   uint16
}

// E2EInitMsg запускает X25519 + Ed25519 рукопожатие Клиент <-> Узел.
type E2EInitMsg struct {
	ClientEcdhPub [32]byte
	ClientRandom  [16]byte
	RoomCode      string
	MinVersion    uint16
	MaxVersion    uint16
}

// E2EResponseMsg завершает E2E-рукопожатие подписанным ответом узла.
type E2EResponseMsg struct {
	NodePubKey       [32]byte
	ServerEcdhPub    [32]byte
	ServerRandom     [16]byte
	Signature        [64]byte
	SelectedVersion  uint16
	ServerMinVersion uint16
	ServerMaxVersion uint16
}

// EncryptedMsg переносит зашифрованный AES-256-GCM внутренний фрейм протокола.
type EncryptedMsg struct {
	Seq        uint64
	Ciphertext []byte
}

// AuthMsg отправляется клиентом для подтверждения личности через Mojang или токен сессии.
type AuthMsg struct {
	Mode         uint8
	Username     string
	UUID         [16]byte
	SessionToken string
}

// AuthAckMsg подтверждает успешную авторизацию и выдаёт токен сессии.
type AuthAckMsg struct {
	UUID          [16]byte
	Username      string
	SessionToken  string
	ExpiresAt     int64
	MaxValidUntil int64
	IsAdmin       bool
}

// RoleUpdateMsg уведомляет активного клиента об изменении прав администратора.
type RoleUpdateMsg struct {
	IsAdmin bool
}

// WorldContextMsg передаёт контекст мира и начальные отпечатки чанков.
type WorldContextMsg struct {
	RawAddress      string
	DimensionID     string
	DimensionTypeID string
	BiomeZoomSeed   int64
	ExternalWorldID string
	ViaLogin        bool
	Fingerprints    []storage.ChunkFingerprint
}

// ChunkFingerprintsMsg передаёт дополнительный пакет отпечатков загруженных чанков.
type ChunkFingerprintsMsg struct {
	DimensionID  string
	Fingerprints []storage.ChunkFingerprint
}

// ContextAckMsg сообщает клиенту определённые сервером backendId и dimensionId.
type ContextAckMsg struct {
	ServerID         int64
	ServerName       string
	BackendID        int64
	BackendName      string
	DimensionID      string
	ResolutionMethod string
}

// SubscribeMsg задаёт прямоугольник чанков вокруг игрока для подписки.
type SubscribeMsg struct {
	MinChunkX int32
	MaxChunkX int32
	MinChunkZ int32
	MaxChunkZ int32
}

// WireLayer описывает слой в Snapshot и UpdatePush (включая drawing_id, автора и геометрию квада модели).
type WireLayer struct {
	DrawingID   int64
	Seq         int64
	AuthorUUID  [16]byte
	AuthorName  string
	CreatedAt   int64
	BlockX      int32
	BlockY      int32
	BlockZ      int32
	SurfaceID   uint16
	Face        uint8
	QuadVerts   [storage.QuadVertsSize]byte
	TexelFormat uint8
	Width       uint16
	Height      uint16
	BlockHash   int64
	Texels      []byte
}

// SnapshotMsg передаёт пакет слоёв в подписанной области.
type SnapshotMsg struct {
	BatchIndex uint16
	BatchTotal uint16
	Layers     []WireLayer
}

// CreateMsg отправляет новый рисунок (набор слоёв) на сервер.
type CreateMsg struct {
	Layers []storage.LayerInput
}

// CreateAckMsg подтверждает сохранение рисунка на сервере.
type CreateAckMsg struct {
	DrawingID int64
	Seq       int64
	CreatedAt int64
}

// UpdatePushMsg рассылает новый рисунок подписанным клиентам.
type UpdatePushMsg struct {
	Layers []WireLayer
}

// EditMsg заменяет все слои своего рисунка (id и место в стеке сохраняются).
type EditMsg struct {
	DrawingID int64
	Layers    []storage.LayerInput
}

// EditAckMsg подтверждает правку рисунка автору.
type EditAckMsg struct {
	DrawingID int64
	Seq       int64
}

// Действия MsgRestore.
const (
	RestoreActionList uint8 = 0
	RestoreActionByID uint8 = 1
	RestoreActionLast uint8 = 2
)

// RestoreMsg — запрос журнала удалений или восстановления рисунка.
type RestoreMsg struct {
	Action    uint8
	DrawingID int64
}

// DeletedEntry — строка журнала удалений для чата: центр и размер в блоках по слоям рисунка.
type DeletedEntry struct {
	DrawingID     int64
	Seq           int64
	AuthorName    string
	DeletedByName string
	DeletedAt     int64
	Layers        uint16
	CenterX       int32
	CenterY       int32
	CenterZ       int32
	SizeX         int32
	SizeY         int32
	SizeZ         int32
}

// RestoreAckMsg — ответ: список (Action=List) или восстановленный рисунок.
type RestoreAckMsg struct {
	Action    uint8
	Entries   []DeletedEntry
	DrawingID int64
	Seq       int64
	Layers    uint16
}

// DeleteMsg requests soft-deletion of a drawing by drawingId (allowed for admins or the drawing author).
type DeleteMsg struct {
	DrawingID int64
}

// DeleteAckMsg подтверждает удаление рисунка инициатору.
type DeleteAckMsg struct {
	DrawingID int64
}

// DeletePushMsg уведомляет клиентов активного мира об удалении рисунка.
type DeletePushMsg struct {
	DrawingID int64
}

// PingMsg и PongMsg поддерживают активность сессии.
type PingMsg struct {
	ClientTimeMs int64
}

type PongMsg struct {
	ClientTimeMs     int64
	ServerTimeMs     int64
	SessionExpiresAt int64
}

// ErrorMsg передаёт структурированную ошибку клиенту.
type ErrorMsg struct {
	Code    uint16
	Message string
}
