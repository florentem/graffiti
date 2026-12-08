package storage

import (
	"bytes"
	"compress/zlib"
	"context"
	"database/sql"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"math"
	"strings"
	"time"
)

const (
	// TexelFormatRGBA8BinaryAlpha — формат v1: zlib-сжатый RGBA8 с бинарной альфой (0 или 255).
	TexelFormatRGBA8BinaryAlpha uint8 = 1

	// FaceArbitrary обозначает наклонную/не-осевую поверхность 3D-модели блока.
	FaceArbitrary uint8 = 6

	// QuadVertsSize — размер 4 вершин квада модели (4 * 3 float32 big-endian).
	QuadVertsSize = 48
)

var (
	ErrInvalidLayerData    = errors.New("invalid graffiti layer data")
	ErrLimitDrawings       = errors.New("per-player drawing limit exceeded")
	ErrLimitTexels         = errors.New("per-player texel limit exceeded")
	ErrLimitBytes          = errors.New("per-player storage byte limit exceeded")
	ErrLimitLayersPerFace  = errors.New("per-surface layer limit exceeded")
	ErrLimitLayersPerBlock = errors.New("per-block layer limit exceeded")
	ErrDrawingNotFound     = errors.New("drawing not found or already deleted")
	ErrNotDrawingAuthor    = errors.New("only the author can edit this drawing")
	ErrRestoreForbidden    = errors.New("you can restore only your own drawings that you deleted yourself")
	ErrNotDeleted          = errors.New("drawing is not deleted")
	ErrDeleteForbidden     = errors.New("permission denied: you can only delete your own drawings")
)

// LayerInput описывает один окрашенный квад 3D-модели блока из запроса Create.
type LayerInput struct {
	BlockX      int32
	BlockY      int32
	BlockZ      int32
	SurfaceID   uint16
	Face        uint8
	QuadVerts   [QuadVertsSize]byte
	TexelFormat uint8
	Width       uint16
	Height      uint16
	BlockHash   int64
	Texels      []byte
}

// StoredLayer описывает слой с метаданными рисунка для Snapshot / UpdatePush.
type StoredLayer struct {
	DrawingID   int64
	Seq         int64
	AuthorUUID  string
	AuthorName  string
	CreatedAt   int64
	BlockX      int32
	BlockY      int32
	BlockZ      int32
	SurfaceID   uint16
	Face        uint8
	QuadVerts   [QuadVertsSize]byte
	ChunkX      int32
	ChunkZ      int32
	TexelFormat uint8
	Width       uint16
	Height      uint16
	Texels      []byte
	BlockHash   int64
}

// CreateDrawingParams задаёт параметры и лимиты создания нового рисунка.
type CreateDrawingParams struct {
	AuthorUUID           string
	AuthorName           string
	ServerID             int64
	BackendID            int64
	DimensionID          string
	Layers               []LayerInput
	MaxLayersPerDrawing  int
	MaxTexelsPerDrawing  int
	MaxDrawingsPerPlayer int
	MaxTexelsPerPlayer   int64
	MaxBytesPerPlayer    int64
	MaxLayersPerFace     int
	MaxLayersPerBlock    int
	MaxLayerTexelsBytes  int
	MinResolution        int
	MaxResolution        int
}

// CreateDrawingResult содержит данные успешно сохранённого рисунка.
type CreateDrawingResult struct {
	DrawingID    int64
	Seq          int64
	CreatedAt    int64
	OpaqueTexels int
	StoredBytes  int64
	StoredLayers []StoredLayer
}

type surfaceKey struct {
	x         int32
	y         int32
	z         int32
	surfaceID uint16
}

type blockKey struct {
	x int32
	y int32
	z int32
}

type quantQuadKey [12]int32

// MakeUnitFaceQuadVerts формирует 48-байтовый буфер вершин стандартной грани единичного куба [0..1]^3.
func MakeUnitFaceQuadVerts(face uint8) [QuadVertsSize]byte {
	var verts [12]float32
	switch face {
	case 0: // DOWN (y=0)
		verts = [12]float32{0, 0, 1, 0, 0, 0, 1, 0, 0, 1, 0, 1}
	case 1: // UP (y=1)
		verts = [12]float32{0, 1, 0, 0, 1, 1, 1, 1, 1, 1, 1, 0}
	case 2: // NORTH (z=0)
		verts = [12]float32{1, 1, 0, 1, 0, 0, 0, 0, 0, 0, 1, 0}
	case 3: // SOUTH (z=1)
		verts = [12]float32{0, 1, 1, 0, 0, 1, 1, 0, 1, 1, 1, 1}
	case 4: // WEST (x=0)
		verts = [12]float32{0, 1, 0, 0, 0, 0, 0, 0, 1, 0, 1, 1}
	default: // EAST (x=1)
		verts = [12]float32{1, 1, 1, 1, 0, 1, 1, 0, 0, 1, 1, 0}
	}
	var out [QuadVertsSize]byte
	for i, f := range verts {
		binary.BigEndian.PutUint32(out[i*4:], math.Float32bits(f))
	}
	return out
}

// ValidateQuadVerts проверяет корректность 4 вершин квада в локальных координатах блока.
func ValidateQuadVerts(qv [QuadVertsSize]byte) error {
	var pts [4][3]float64
	for v := 0; v < 4; v++ {
		for c := 0; c < 3; c++ {
			bits := binary.BigEndian.Uint32(qv[(v*3+c)*4:])
			val := float64(math.Float32frombits(bits))
			if math.IsNaN(val) || math.IsInf(val, 0) || val < -2.0 || val > 3.0 {
				return fmt.Errorf("%w: invalid quad vertex coordinate %v", ErrInvalidLayerData, val)
			}
			pts[v][c] = val
		}
	}
	// Проверяем невырожденность площади квада (сумма площадей двух треугольников).
	ax, ay, az := pts[1][0]-pts[0][0], pts[1][1]-pts[0][1], pts[1][2]-pts[0][2]
	bx, by, bz := pts[2][0]-pts[0][0], pts[2][1]-pts[0][1], pts[2][2]-pts[0][2]
	cx, cy, cz := pts[3][0]-pts[0][0], pts[3][1]-pts[0][1], pts[3][2]-pts[0][2]

	c1x, c1y, c1z := ay*bz-az*by, az*bx-ax*bz, ax*by-ay*bx
	c2x, c2y, c2z := by*cz-bz*cy, bz*cx-bx*cz, bx*cy-by*cx
	area2 := math.Sqrt(c1x*c1x+c1y*c1y+c1z*c1z) + math.Sqrt(c2x*c2x+c2y*c2y+c2z*c2z)
	if area2 < 1e-6 {
		return fmt.Errorf("%w: degenerate quad geometry", ErrInvalidLayerData)
	}
	return nil
}

// ValidateAndCountOpaqueTexels распаковывает zlib-тексели, проверяет геометрию, бинарную альфу и считает окрашенные тексели.
func ValidateAndCountOpaqueTexels(layer LayerInput, minRes, maxRes int) (int, error) {
	opaque, _, err := validateAndRecompressTexels(layer, minRes, maxRes, 0)
	return opaque, err
}

func validateAndRecompressTexels(layer LayerInput, minRes, maxRes, maxCompressedBytes int) (int, []byte, error) {
	if layer.Face > FaceArbitrary {
		return 0, nil, fmt.Errorf("%w: invalid face %d", ErrInvalidLayerData, layer.Face)
	}
	if err := ValidateQuadVerts(layer.QuadVerts); err != nil {
		return 0, nil, err
	}
	if layer.TexelFormat != TexelFormatRGBA8BinaryAlpha {
		return 0, nil, fmt.Errorf("%w: unsupported texel_format %d", ErrInvalidLayerData, layer.TexelFormat)
	}
	w, h := int(layer.Width), int(layer.Height)
	if w < minRes || w > maxRes || h < minRes || h > maxRes {
		return 0, nil, fmt.Errorf("%w: invalid layer size %dx%d", ErrInvalidLayerData, w, h)
	}
	if len(layer.Texels) == 0 {
		return 0, nil, fmt.Errorf("%w: empty texels buffer", ErrInvalidLayerData)
	}

	expectedBytes := w * h * 4
	maxInputBytes := expectedBytes + 1024
	if len(layer.Texels) > maxInputBytes {
		return 0, nil, fmt.Errorf("%w: compressed texels buffer %d exceeds maximum %d", ErrInvalidLayerData, len(layer.Texels), maxInputBytes)
	}

	zr, err := zlib.NewReader(bytes.NewReader(layer.Texels))
	if err != nil {
		return 0, nil, fmt.Errorf("%w: zlib header error: %v", ErrInvalidLayerData, err)
	}
	defer func() { _ = zr.Close() }()

	// Защита от zip-бомб: читаем не более expectedBytes+1 байт.
	raw, err := io.ReadAll(io.LimitReader(zr, int64(expectedBytes)+1))
	if err != nil {
		return 0, nil, fmt.Errorf("%w: zlib decompression error: %v", ErrInvalidLayerData, err)
	}
	if len(raw) != expectedBytes {
		return 0, nil, fmt.Errorf("%w: RGBA8 size %d != expected %d", ErrInvalidLayerData, len(raw), expectedBytes)
	}
	if err := zr.Close(); err != nil {
		return 0, nil, fmt.Errorf("%w: zlib trailing/checksum error: %v", ErrInvalidLayerData, err)
	}

	opaque := 0
	for i := 0; i < len(raw); i += 4 {
		a := raw[i+3]
		if a == 255 {
			if !IsAllowedMapArtRGB(raw[i], raw[i+1], raw[i+2]) {
				return 0, nil, fmt.Errorf("%w: color (%d,%d,%d) is outside the survival map-art palette",
					ErrInvalidLayerData, raw[i], raw[i+1], raw[i+2])
			}
			opaque++
		} else if a == 0 {
			// Clear hidden RGB bytes inside transparent pixels to prevent steganographic padding bloat.
			raw[i], raw[i+1], raw[i+2] = 0, 0, 0
		} else {
			return 0, nil, fmt.Errorf("%w: alpha must be binary (0 or 255), got %d", ErrInvalidLayerData, a)
		}
	}
	if opaque == 0 {
		return 0, nil, fmt.Errorf("%w: layer contains no opaque texels", ErrInvalidLayerData)
	}

	// Пережимаем каноническим zlib-потоком на сервере, чтобы отсечь несжатые stored-блоки и раздувание БД.
	var rebuf bytes.Buffer
	zw := zlib.NewWriter(&rebuf)
	if _, err := zw.Write(raw); err != nil {
		_ = zw.Close()
		return 0, nil, err
	}
	if err := zw.Close(); err != nil {
		return 0, nil, err
	}
	recompressed := rebuf.Bytes()
	if maxCompressedBytes > 0 && len(recompressed) > maxCompressedBytes {
		return 0, nil, fmt.Errorf("%w: compressed layer texels %d > limit %d bytes", ErrInvalidLayerData, len(recompressed), maxCompressedBytes)
	}
	return opaque, recompressed, nil
}

// CreateDrawing атомарно проверяет лимиты и сохраняет рисунок со всеми слоями в одной транзакции.
func (s *Store) CreateDrawing(ctx context.Context, p CreateDrawingParams) (CreateDrawingResult, error) {
	totalOpaque, totalBytes, normLayers, err := validateDrawingLayers(
		p.Layers, p.MaxLayersPerDrawing, p.MaxTexelsPerDrawing, p.MinResolution, p.MaxResolution, p.MaxLayerTexelsBytes,
	)
	if err != nil {
		return CreateDrawingResult{}, err
	}

	now := time.Now().UnixMilli()
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return CreateDrawingResult{}, err
	}
	defer func() { _ = tx.Rollback() }()

	if err := checkPlayerQuotaTx(ctx, tx, p.AuthorUUID, 0, 1, int64(totalOpaque), totalBytes,
		p.MaxDrawingsPerPlayer, p.MaxTexelsPerPlayer, p.MaxBytesPerPlayer); err != nil {
		return CreateDrawingResult{}, err
	}

	if err := checkPlacementLimitsTx(ctx, tx, 0, p.ServerID, p.BackendID, p.DimensionID,
		normLayers, p.MaxLayersPerFace, p.MaxLayersPerBlock); err != nil {
		return CreateDrawingResult{}, err
	}

	var nextSeq int64
	if err := tx.QueryRowContext(ctx, `
		SELECT COALESCE(MAX(seq), 0) + 1
		FROM drawings
		WHERE server_id = ? AND backend_id = ? AND dimension_id = ?
	`, p.ServerID, p.BackendID, p.DimensionID).Scan(&nextSeq); err != nil {
		return CreateDrawingResult{}, err
	}

	res, err := tx.ExecContext(ctx, `
		INSERT INTO drawings(author_uuid, author_name, server_id, backend_id, dimension_id, seq, opaque_texels, stored_bytes, created_at, deleted_at, deleted_by)
		VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, NULL)
	`, p.AuthorUUID, p.AuthorName, p.ServerID, p.BackendID, p.DimensionID, nextSeq, totalOpaque, totalBytes, now)
	if err != nil {
		return CreateDrawingResult{}, err
	}
	drawingID, err := res.LastInsertId()
	if err != nil {
		return CreateDrawingResult{}, err
	}

	stored, err := insertDrawingLayers(ctx, tx, drawingID, nextSeq, p.AuthorUUID, p.AuthorName, now, normLayers)
	if err != nil {
		return CreateDrawingResult{}, err
	}

	if err := tx.Commit(); err != nil {
		return CreateDrawingResult{}, err
	}

	return CreateDrawingResult{
		DrawingID:    drawingID,
		Seq:          nextSeq,
		CreatedAt:    now,
		OpaqueTexels: totalOpaque,
		StoredBytes:  totalBytes,
		StoredLayers: stored,
	}, nil
}

// QueryLayersInChunks возвращает все активные слои (deleted_at IS NULL) в прямоугольнике чанков,
// отсортированные по возрастанию seq.
func (s *Store) QueryLayersInChunks(
	ctx context.Context,
	serverID int64,
	backendID int64,
	dimensionID string,
	minChunkX, maxChunkX, minChunkZ, maxChunkZ int32,
) ([]StoredLayer, error) {
	layers, _, err := s.QueryLayersInChunksLimited(
		ctx, serverID, backendID, dimensionID, minChunkX, maxChunkX, minChunkZ, maxChunkZ, 0,
	)
	return layers, err
}

// QueryLayersInChunksLimited читает активные слои из SQLite, прерывая выборку сразу при превышении maxBytes,
// чтобы не загружать в RAM десятки мегабайт при крупной зоне.
func (s *Store) QueryLayersInChunksLimited(
	ctx context.Context,
	serverID int64,
	backendID int64,
	dimensionID string,
	minChunkX, maxChunkX, minChunkZ, maxChunkZ int32,
	maxBytes int64,
) ([]StoredLayer, bool, error) {
	rows, err := s.readDB().QueryContext(ctx, `
		SELECT
			l.drawing_id, d.seq, d.author_uuid, d.author_name, d.created_at,
			l.block_x, l.block_y, l.block_z, l.surface_id, l.face, l.quad_verts,
			l.chunk_x, l.chunk_z, l.texel_format, l.width, l.height, l.texels, l.block_hash
		FROM layers l
		INNER JOIN drawings d ON d.id = l.drawing_id
		WHERE d.deleted_at IS NULL
		  AND d.server_id = ?
		  AND d.backend_id = ?
		  AND d.dimension_id = ?
		  AND l.chunk_x BETWEEN ? AND ?
		  AND l.chunk_z BETWEEN ? AND ?
		ORDER BY d.seq ASC, l.block_x ASC, l.block_y ASC, l.block_z ASC, l.surface_id ASC
	`, serverID, backendID, dimensionID, minChunkX, maxChunkX, minChunkZ, maxChunkZ)
	if err != nil {
		return nil, false, err
	}
	defer func() { _ = rows.Close() }()
	return scanStoredLayers(rows, maxBytes)
}

// scanStoredLayers читает строки слоёв в колонках QueryLayersInChunks и останавливается при достижении maxBytes.
func isAllZeroBytes(b []byte) bool {
	for _, v := range b {
		if v != 0 {
			return false
		}
	}
	return len(b) > 0
}

func scanStoredLayers(rows *sql.Rows, maxBytes int64) ([]StoredLayer, bool, error) {
	const wireOverheadEstimate = 112
	var out []StoredLayer
	var totalBytes int64
	truncated := false
	for rows.Next() {
		var item StoredLayer
		var surfInt, faceInt, fmtInt, wInt, hInt int
		var qvBytes []byte
		if err := rows.Scan(
			&item.DrawingID, &item.Seq, &item.AuthorUUID, &item.AuthorName, &item.CreatedAt,
			&item.BlockX, &item.BlockY, &item.BlockZ, &surfInt, &faceInt, &qvBytes,
			&item.ChunkX, &item.ChunkZ, &fmtInt, &wInt, &hInt, &item.Texels, &item.BlockHash,
		); err != nil {
			return nil, false, err
		}
		item.SurfaceID = uint16(surfInt)
		item.Face = uint8(faceInt)
		if len(qvBytes) == QuadVertsSize && !isAllZeroBytes(qvBytes) {
			copy(item.QuadVerts[:], qvBytes)
		} else {
			item.QuadVerts = MakeUnitFaceQuadVerts(item.Face)
		}
		item.TexelFormat = uint8(fmtInt)
		item.Width = uint16(wInt)
		item.Height = uint16(hInt)
		est := int64(wireOverheadEstimate + len(item.AuthorName) + len(item.Texels))
		if maxBytes > 0 && totalBytes+est > maxBytes {
			truncated = true
			break
		}
		totalBytes += est
		out = append(out, item)
	}
	return out, truncated, rows.Err()
}

// DeleteDrawingResult содержит метаданные мягко удалённого рисунка.
type DeleteDrawingResult struct {
	DrawingID  int64
	AuthorUUID string
	AuthorName string
	Seq        int64
	DeletedAt  int64
}

// DeleteDrawing soft-deletes a drawing (deleted_at, deleted_by) within the given world/backend/dimension.
// Non-admin callers (allowAnyAuthor == false) may only delete drawings they authored.
func (s *Store) DeleteDrawing(
	ctx context.Context,
	drawingID int64,
	deletedByUUID string,
	allowAnyAuthor bool,
	serverID int64,
	backendID int64,
	dimensionID string,
) (DeleteDrawingResult, error) {
	return s.DeleteDrawingWithRetention(ctx, drawingID, deletedByUUID, allowAnyAuthor, serverID, backendID, dimensionID, 0, 0, 0)
}

// DeleteDrawingWithRetention мягко удаляет рисунок и при необходимости ограничивает корзину
// (по числу, байтам самоудалений автора и TTL устаревших записей), предотвращая бесконечный рост БД.
func (s *Store) DeleteDrawingWithRetention(
	ctx context.Context,
	drawingID int64,
	deletedByUUID string,
	allowAnyAuthor bool,
	serverID int64,
	backendID int64,
	dimensionID string,
	maxSelfDeletedCount int,
	maxSelfDeletedBytes int64,
	retentionMs int64,
) (DeleteDrawingResult, error) {
	if drawingID <= 0 {
		return DeleteDrawingResult{}, ErrDrawingNotFound
	}

	now := time.Now().UnixMilli()
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return DeleteDrawingResult{}, err
	}
	defer func() { _ = tx.Rollback() }()

	var (
		rowServerID  int64
		rowBackendID int64
		rowDimID     string
		authorUUID   string
		authorName   string
		seq          int64
		deletedAt    sql.NullInt64
	)
	err = tx.QueryRowContext(ctx, `
		SELECT server_id, backend_id, dimension_id, author_uuid, author_name, seq, deleted_at
		FROM drawings
		WHERE id = ?
	`, drawingID).Scan(&rowServerID, &rowBackendID, &rowDimID, &authorUUID, &authorName, &seq, &deletedAt)
	if err != nil {
		if errors.Is(err, sql.ErrNoRows) {
			return DeleteDrawingResult{}, ErrDrawingNotFound
		}
		return DeleteDrawingResult{}, err
	}
	if deletedAt.Valid || rowServerID != serverID || rowBackendID != backendID || rowDimID != dimensionID {
		return DeleteDrawingResult{}, ErrDrawingNotFound
	}
	if !allowAnyAuthor && !strings.EqualFold(strings.TrimSpace(authorUUID), strings.TrimSpace(deletedByUUID)) {
		return DeleteDrawingResult{}, ErrDeleteForbidden
	}

	res, err := tx.ExecContext(ctx, `
		UPDATE drawings
		SET deleted_at = ?, deleted_by = ?
		WHERE id = ? AND deleted_at IS NULL
	`, now, deletedByUUID, drawingID)
	if err != nil {
		return DeleteDrawingResult{}, err
	}
	affected, err := res.RowsAffected()
	if err != nil {
		return DeleteDrawingResult{}, err
	}
	if affected == 0 {
		return DeleteDrawingResult{}, ErrDrawingNotFound
	}

	if retentionMs > 0 {
		if _, err := purgeExpiredTx(ctx, tx, now-retentionMs, 256); err != nil {
			return DeleteDrawingResult{}, err
		}
	}

	if strings.EqualFold(strings.TrimSpace(authorUUID), strings.TrimSpace(deletedByUUID)) &&
		(maxSelfDeletedCount > 0 || maxSelfDeletedBytes > 0) {
		rows, err := tx.QueryContext(ctx, `
			SELECT id, stored_bytes
			FROM drawings
			WHERE author_uuid = ? AND deleted_at IS NOT NULL AND LOWER(COALESCE(deleted_by, '')) = LOWER(?)
			ORDER BY deleted_at DESC, id DESC
		`, authorUUID, deletedByUUID)
		if err != nil {
			return DeleteDrawingResult{}, err
		}
		var (
			keptCount int
			keptBytes int64
			toPurge   []int64
		)
		for rows.Next() {
			var id int64
			var sb int64
			if err := rows.Scan(&id, &sb); err != nil {
				_ = rows.Close()
				return DeleteDrawingResult{}, err
			}
			overCount := maxSelfDeletedCount > 0 && keptCount >= maxSelfDeletedCount
			overBytes := maxSelfDeletedBytes > 0 && keptBytes+sb > maxSelfDeletedBytes
			if overCount || overBytes {
				toPurge = append(toPurge, id)
				continue
			}
			keptCount++
			keptBytes += sb
		}
		if err := rows.Close(); err != nil {
			return DeleteDrawingResult{}, err
		}
		if err := rows.Err(); err != nil {
			return DeleteDrawingResult{}, err
		}
		if err := purgeDrawingIDsTx(ctx, tx, toPurge); err != nil {
			return DeleteDrawingResult{}, err
		}
	}

	if err := tx.Commit(); err != nil {
		return DeleteDrawingResult{}, err
	}
	return DeleteDrawingResult{
		DrawingID:  drawingID,
		AuthorUUID: authorUUID,
		AuthorName: authorName,
		Seq:        seq,
		DeletedAt:  now,
	}, nil
}

// PurgeExpiredDeletedDrawings физически удаляет старые soft-deleted рисунки и их слои из SQLite.
func (s *Store) PurgeExpiredDeletedDrawings(ctx context.Context, olderThanMs int64) (int64, error) {
	if olderThanMs <= 0 {
		return 0, nil
	}
	cutoff := time.Now().UnixMilli() - olderThanMs
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return 0, err
	}
	defer func() { _ = tx.Rollback() }()

	n, err := purgeExpiredTx(ctx, tx, cutoff, 0)
	if err != nil {
		return 0, err
	}
	if err := tx.Commit(); err != nil {
		return 0, err
	}
	return n, nil
}

func purgeExpiredTx(ctx context.Context, tx *sql.Tx, cutoffMs int64, limit int) (int64, error) {
	query := `SELECT id FROM drawings WHERE deleted_at IS NOT NULL AND deleted_at < ? ORDER BY deleted_at ASC, id ASC`
	var args []any
	args = append(args, cutoffMs)
	if limit > 0 {
		query += ` LIMIT ?`
		args = append(args, limit)
	}
	rows, err := tx.QueryContext(ctx, query, args...)
	if err != nil {
		return 0, err
	}
	var ids []int64
	for rows.Next() {
		var id int64
		if err := rows.Scan(&id); err != nil {
			_ = rows.Close()
			return 0, err
		}
		ids = append(ids, id)
	}
	_ = rows.Close()
	if err := rows.Err(); err != nil {
		return 0, err
	}
	if err := purgeDrawingIDsTx(ctx, tx, ids); err != nil {
		return 0, err
	}
	return int64(len(ids)), nil
}

func purgeDrawingIDsTx(ctx context.Context, tx *sql.Tx, ids []int64) error {
	if len(ids) == 0 {
		return nil
	}
	delLayers, err := tx.PrepareContext(ctx, `DELETE FROM layers WHERE drawing_id = ?`)
	if err != nil {
		return err
	}
	defer func() { _ = delLayers.Close() }()
	delDrawing, err := tx.PrepareContext(ctx, `DELETE FROM drawings WHERE id = ?`)
	if err != nil {
		return err
	}
	defer func() { _ = delDrawing.Close() }()

	for _, id := range ids {
		if _, err := delLayers.ExecContext(ctx, id); err != nil {
			return err
		}
		if _, err := delDrawing.ExecContext(ctx, id); err != nil {
			return err
		}
	}
	return nil
}

func checkPlayerQuotaTx(
	ctx context.Context, tx *sql.Tx,
	authorUUID string, excludeDrawingID int64,
	addDrawings int, addTexels int64, addBytes int64,
	maxDrawings int, maxTexels int64, maxBytes int64,
) error {
	var (
		playerDrawings int
		playerTexels   int64
		playerBytes    int64
	)
	if err := tx.QueryRowContext(ctx, `
		SELECT
			COALESCE(SUM(CASE WHEN deleted_at IS NULL OR LOWER(COALESCE(deleted_by, '')) <> LOWER(author_uuid) THEN 1 ELSE 0 END), 0),
			COALESCE(SUM(CASE WHEN deleted_at IS NULL OR LOWER(COALESCE(deleted_by, '')) <> LOWER(author_uuid) THEN opaque_texels ELSE 0 END), 0),
			COALESCE(SUM(CASE WHEN deleted_at IS NULL OR LOWER(COALESCE(deleted_by, '')) <> LOWER(author_uuid) THEN stored_bytes ELSE 0 END), 0)
		FROM drawings
		WHERE author_uuid = ? AND id <> ?
	`, authorUUID, excludeDrawingID).Scan(&playerDrawings, &playerTexels, &playerBytes); err != nil {
		return err
	}
	if addDrawings > 0 && playerDrawings+addDrawings > maxDrawings {
		return fmt.Errorf("%w (%d/%d)", ErrLimitDrawings, playerDrawings, maxDrawings)
	}
	if playerTexels+addTexels > maxTexels {
		return fmt.Errorf("%w (%d+%d > %d)", ErrLimitTexels, playerTexels, addTexels, maxTexels)
	}
	if maxBytes > 0 && playerBytes+addBytes > maxBytes {
		return fmt.Errorf("%w (%d+%d > %d bytes)", ErrLimitBytes, playerBytes, addBytes, maxBytes)
	}
	return nil
}

func quantizeQuadVerts(qv [QuadVertsSize]byte) quantQuadKey {
	var key quantQuadKey
	for i := 0; i < 12; i++ {
		val := float64(math.Float32frombits(binary.BigEndian.Uint32(qv[i*4:])))
		if math.IsNaN(val) || math.IsInf(val, 0) {
			key[i] = math.MinInt32
			continue
		}
		if val > 1e6 {
			val = 1e6
		} else if val < -1e6 {
			val = -1e6
		}
		key[i] = int32(math.Round(val * 64.0))
	}
	return key
}

func checkPlacementLimitsTx(
	ctx context.Context, tx *sql.Tx,
	excludeDrawingID int64, serverID, backendID int64, dimensionID string,
	layers []LayerInput, maxPerFace, maxPerBlock int,
) error {
	if maxPerBlock <= 0 {
		maxPerBlock = max(maxPerFace*3, 24)
	}
	type blockCounts struct {
		total   int
		surface map[uint16]int
		quad    map[quantQuadKey]int
	}

	blocks := make(map[blockKey]*blockCounts, len(layers))
	queryStmt, err := tx.PrepareContext(ctx, `
		SELECT l.surface_id, l.face, l.quad_verts
		FROM layers l
		INNER JOIN drawings d ON d.id = l.drawing_id
		WHERE d.deleted_at IS NULL
		  AND d.id <> ?
		  AND d.server_id = ?
		  AND d.backend_id = ?
		  AND d.dimension_id = ?
		  AND l.block_x = ? AND l.block_y = ? AND l.block_z = ?
	`)
	if err != nil {
		return err
	}
	defer func() { _ = queryStmt.Close() }()

	loadBlock := func(bk blockKey) (*blockCounts, error) {
		if existing, ok := blocks[bk]; ok {
			return existing, nil
		}
		bc := &blockCounts{
			surface: make(map[uint16]int),
			quad:    make(map[quantQuadKey]int),
		}
		rows, err := queryStmt.QueryContext(ctx, excludeDrawingID, serverID, backendID, dimensionID, bk.x, bk.y, bk.z)
		if err != nil {
			return nil, err
		}
		for rows.Next() {
			var surfInt, faceInt int
			var qvBytes []byte
			if err := rows.Scan(&surfInt, &faceInt, &qvBytes); err != nil {
				_ = rows.Close()
				return nil, err
			}
			bc.total++
			bc.surface[uint16(surfInt)]++
			var qv [QuadVertsSize]byte
			if len(qvBytes) == QuadVertsSize && !isAllZeroBytes(qvBytes) {
				copy(qv[:], qvBytes)
			} else {
				qv = MakeUnitFaceQuadVerts(uint8(faceInt))
			}
			bc.quad[quantizeQuadVerts(qv)]++
		}
		if err := rows.Close(); err != nil {
			return nil, err
		}
		if err := rows.Err(); err != nil {
			return nil, err
		}
		blocks[bk] = bc
		return bc, nil
	}

	for _, layer := range layers {
		bk := blockKey{x: layer.BlockX, y: layer.BlockY, z: layer.BlockZ}
		bc, err := loadBlock(bk)
		if err != nil {
			return err
		}
		bc.total++
		if bc.total > maxPerBlock {
			return fmt.Errorf("%w: block (%d,%d,%d) would exceed %d/%d layers",
				ErrLimitLayersPerBlock, layer.BlockX, layer.BlockY, layer.BlockZ, bc.total, maxPerBlock)
		}
		bc.surface[layer.SurfaceID]++
		if bc.surface[layer.SurfaceID] > maxPerFace {
			return fmt.Errorf("%w: (%d,%d,%d surface=%d) already has %d/%d layers",
				ErrLimitLayersPerFace, layer.BlockX, layer.BlockY, layer.BlockZ, layer.SurfaceID, bc.surface[layer.SurfaceID]-1, maxPerFace)
		}
		qk := quantizeQuadVerts(layer.QuadVerts)
		bc.quad[qk]++
		if bc.quad[qk] > maxPerFace {
			return fmt.Errorf("%w: (%d,%d,%d quad) already has %d/%d layers",
				ErrLimitLayersPerFace, layer.BlockX, layer.BlockY, layer.BlockZ, bc.quad[qk]-1, maxPerFace)
		}
	}
	return nil
}

// validateDrawingLayers проверяет состав слоёв рисунка (без дублей поверхностей, лимиты, палитра),
// пережимает тексели каноническим zlib и считает тексели + размер BLOB в БД.
func validateDrawingLayers(layers []LayerInput, maxLayers, maxTexels, minRes, maxRes, maxLayerTexelBytes int) (int, int64, []LayerInput, error) {
	if len(layers) == 0 {
		return 0, 0, nil, fmt.Errorf("%w: drawing has no layers", ErrInvalidLayerData)
	}
	if len(layers) > maxLayers {
		return 0, 0, nil, fmt.Errorf("%w: layer count %d > limit %d", ErrInvalidLayerData, len(layers), maxLayers)
	}
	seenSurfaces := make(map[surfaceKey]struct{}, len(layers))
	norm := make([]LayerInput, len(layers))
	totalOpaque := 0
	var totalArea int64
	maxArea := max(int64(maxTexels)*16, 262144)
	var totalBytes int64
	for i, layer := range layers {
		if layer.BlockX < -30_000_000 || layer.BlockX > 30_000_000 ||
			layer.BlockZ < -30_000_000 || layer.BlockZ > 30_000_000 ||
			layer.BlockY < -2048 || layer.BlockY > 4096 {
			return 0, 0, nil, fmt.Errorf("%w: block coordinates (%d,%d,%d) out of world bounds",
				ErrInvalidLayerData, layer.BlockX, layer.BlockY, layer.BlockZ)
		}
		sk := surfaceKey{x: layer.BlockX, y: layer.BlockY, z: layer.BlockZ, surfaceID: layer.SurfaceID}
		if _, dup := seenSurfaces[sk]; dup {
			return 0, 0, nil, fmt.Errorf("%w: duplicate surface (%d,%d,%d surface=%d) in one drawing",
				ErrInvalidLayerData, layer.BlockX, layer.BlockY, layer.BlockZ, layer.SurfaceID)
		}
		seenSurfaces[sk] = struct{}{}

		opaque, recompressed, err := validateAndRecompressTexels(layer, minRes, maxRes, maxLayerTexelBytes)
		if err != nil {
			return 0, 0, nil, err
		}
		totalArea += int64(layer.Width) * int64(layer.Height)
		if totalArea > maxArea {
			return 0, 0, nil, fmt.Errorf("%w: total decoded canvas area %d > limit %d", ErrInvalidLayerData, totalArea, maxArea)
		}
		totalOpaque += opaque
		if totalOpaque > maxTexels {
			return 0, 0, nil, fmt.Errorf("%w: texels in drawing > limit %d", ErrInvalidLayerData, maxTexels)
		}
		layer.Texels = recompressed
		norm[i] = layer
		totalBytes += int64(len(recompressed) + QuadVertsSize)
	}
	return totalOpaque, totalBytes, norm, nil
}

// insertDrawingLayers записывает слои рисунка и возвращает их в виде для рассылки клиентам.
func insertDrawingLayers(
	ctx context.Context, tx *sql.Tx,
	drawingID, seq int64, authorUUID, authorName string, createdAt int64,
	layers []LayerInput,
) ([]StoredLayer, error) {
	insertLayerStmt, err := tx.PrepareContext(ctx, `
		INSERT INTO layers(drawing_id, block_x, block_y, block_z, surface_id, face, quad_verts, chunk_x, chunk_z, texel_format, width, height, texels, block_hash)
		VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
	`)
	if err != nil {
		return nil, err
	}
	defer func() { _ = insertLayerStmt.Close() }()

	stored := make([]StoredLayer, 0, len(layers))
	for _, layer := range layers {
		cx := layer.BlockX >> 4
		cz := layer.BlockZ >> 4
		qvSlice := layer.QuadVerts[:]
		if _, err := insertLayerStmt.ExecContext(ctx,
			drawingID, layer.BlockX, layer.BlockY, layer.BlockZ,
			int(layer.SurfaceID), int(layer.Face), qvSlice,
			cx, cz, int(layer.TexelFormat), int(layer.Width), int(layer.Height),
			layer.Texels, layer.BlockHash,
		); err != nil {
			return nil, err
		}
		stored = append(stored, StoredLayer{
			DrawingID:   drawingID,
			Seq:         seq,
			AuthorUUID:  authorUUID,
			AuthorName:  authorName,
			CreatedAt:   createdAt,
			BlockX:      layer.BlockX,
			BlockY:      layer.BlockY,
			BlockZ:      layer.BlockZ,
			SurfaceID:   layer.SurfaceID,
			Face:        layer.Face,
			QuadVerts:   layer.QuadVerts,
			ChunkX:      cx,
			ChunkZ:      cz,
			TexelFormat: layer.TexelFormat,
			Width:       layer.Width,
			Height:      layer.Height,
			Texels:      layer.Texels,
			BlockHash:   layer.BlockHash,
		})
	}
	return stored, nil
}

// EditDrawingParams описывает замену слоёв существующего рисунка его автором.
type EditDrawingParams struct {
	DrawingID           int64
	EditorUUID          string
	ServerID            int64
	BackendID           int64
	DimensionID         string
	Layers              []LayerInput
	MaxLayersPerDrawing int
	MaxTexelsPerDrawing int
	MaxTexelsPerPlayer  int64
	MaxBytesPerPlayer   int64
	MaxLayersPerFace    int
	MaxLayersPerBlock   int
	MaxLayerTexelsBytes int
	MinResolution       int
	MaxResolution       int
}

// EditDrawingResult — сохранённая новая версия рисунка (drawing_id, seq и авторство прежние).
type EditDrawingResult struct {
	Seq          int64
	OpaqueTexels int
	StoredBytes  int64
	StoredLayers []StoredLayer
}

// EditDrawing атомарно заменяет все слои рисунка. Редактировать может только автор (и не администратор
// чужой рисунок); drawing_id, seq (место в стеке) и авторство сохраняются. Квоты считаются так, будто
// старой версии нет: тексели игрока без неё, слои на поверхности без слоёв этого же рисунка.
func (s *Store) EditDrawing(ctx context.Context, p EditDrawingParams) (EditDrawingResult, error) {
	totalOpaque, totalBytes, normLayers, err := validateDrawingLayers(
		p.Layers, p.MaxLayersPerDrawing, p.MaxTexelsPerDrawing, p.MinResolution, p.MaxResolution, p.MaxLayerTexelsBytes,
	)
	if err != nil {
		return EditDrawingResult{}, err
	}

	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return EditDrawingResult{}, err
	}
	defer func() { _ = tx.Rollback() }()

	var authorUUID, authorName string
	var seq, createdAt int64
	err = tx.QueryRowContext(ctx, `
		SELECT author_uuid, author_name, seq, created_at
		FROM drawings
		WHERE id = ? AND server_id = ? AND backend_id = ? AND dimension_id = ? AND deleted_at IS NULL
	`, p.DrawingID, p.ServerID, p.BackendID, p.DimensionID).Scan(&authorUUID, &authorName, &seq, &createdAt)
	if errors.Is(err, sql.ErrNoRows) {
		return EditDrawingResult{}, ErrDrawingNotFound
	}
	if err != nil {
		return EditDrawingResult{}, err
	}
	if authorUUID != p.EditorUUID {
		return EditDrawingResult{}, ErrNotDrawingAuthor
	}

	if err := checkPlayerQuotaTx(ctx, tx, authorUUID, p.DrawingID, 0, int64(totalOpaque), totalBytes,
		0, p.MaxTexelsPerPlayer, p.MaxBytesPerPlayer); err != nil {
		return EditDrawingResult{}, err
	}

	if err := checkPlacementLimitsTx(ctx, tx, p.DrawingID, p.ServerID, p.BackendID, p.DimensionID,
		normLayers, p.MaxLayersPerFace, p.MaxLayersPerBlock); err != nil {
		return EditDrawingResult{}, err
	}

	if _, err := tx.ExecContext(ctx, `DELETE FROM layers WHERE drawing_id = ?`, p.DrawingID); err != nil {
		return EditDrawingResult{}, err
	}
	if _, err := tx.ExecContext(ctx, `UPDATE drawings SET opaque_texels = ?, stored_bytes = ? WHERE id = ?`, totalOpaque, totalBytes, p.DrawingID); err != nil {
		return EditDrawingResult{}, err
	}
	stored, err := insertDrawingLayers(ctx, tx, p.DrawingID, seq, authorUUID, authorName, createdAt, normLayers)
	if err != nil {
		return EditDrawingResult{}, err
	}
	if err := tx.Commit(); err != nil {
		return EditDrawingResult{}, err
	}
	return EditDrawingResult{Seq: seq, OpaqueTexels: totalOpaque, StoredBytes: totalBytes, StoredLayers: stored}, nil
}

// DeletedDrawing — запись журнала удалений: кто, когда и где (габариты по блокам слоёв).
type DeletedDrawing struct {
	ID               int64
	Seq              int64
	AuthorUUID       string
	AuthorName       string
	DeletedBy        string
	DeletedAt        int64
	ServerID         int64
	BackendID        int64
	DimensionID      string
	Layers           int
	MinX, MinY, MinZ int32
	MaxX, MaxY, MaxZ int32
}

// DeletedFilter ограничивает журнал удалений.
type DeletedFilter struct {
	// AnyWorld — без фильтра по миру (консоль сервера); иначе только ServerID/BackendID/DimensionID.
	AnyWorld    bool
	ServerID    int64
	BackendID   int64
	DimensionID string
	// SelfDeletedBy — только рисунки этого игрока, удалённые им самим (для не-админов).
	SelfDeletedBy string
}

// ListDeletedDrawings возвращает последние soft-deleted рисунки, новые первыми.
func (s *Store) ListDeletedDrawings(ctx context.Context, f DeletedFilter, limit int) ([]DeletedDrawing, error) {
	if limit <= 0 {
		limit = 10
	}
	query := `
		SELECT d.id, d.seq, d.author_uuid, d.author_name, COALESCE(d.deleted_by, ''), d.deleted_at,
		       d.server_id, d.backend_id, d.dimension_id,
		       COUNT(l.drawing_id),
		       COALESCE(MIN(l.block_x), 0), COALESCE(MIN(l.block_y), 0), COALESCE(MIN(l.block_z), 0),
		       COALESCE(MAX(l.block_x), 0), COALESCE(MAX(l.block_y), 0), COALESCE(MAX(l.block_z), 0)
		FROM drawings d
		LEFT JOIN layers l ON l.drawing_id = d.id
		WHERE d.deleted_at IS NOT NULL`
	var args []any
	if !f.AnyWorld {
		query += ` AND d.server_id = ? AND d.backend_id = ? AND d.dimension_id = ?`
		args = append(args, f.ServerID, f.BackendID, f.DimensionID)
	}
	if f.SelfDeletedBy != "" {
		query += ` AND d.author_uuid = ? AND d.deleted_by = ?`
		args = append(args, f.SelfDeletedBy, f.SelfDeletedBy)
	}
	query += ` GROUP BY d.id ORDER BY d.deleted_at DESC, d.id DESC LIMIT ?`
	args = append(args, limit)

	rows, err := s.readDB().QueryContext(ctx, query, args...)
	if err != nil {
		return nil, err
	}
	defer func() { _ = rows.Close() }()
	var out []DeletedDrawing
	for rows.Next() {
		var d DeletedDrawing
		if err := rows.Scan(&d.ID, &d.Seq, &d.AuthorUUID, &d.AuthorName, &d.DeletedBy, &d.DeletedAt,
			&d.ServerID, &d.BackendID, &d.DimensionID, &d.Layers,
			&d.MinX, &d.MinY, &d.MinZ, &d.MaxX, &d.MaxY, &d.MaxZ); err != nil {
			return nil, err
		}
		out = append(out, d)
	}
	return out, rows.Err()
}

// RestoreDrawingParams — снятие soft-delete с рисунка.
type RestoreDrawingParams struct {
	DrawingID     int64
	RequesterUUID string
	// Admin — может восстановить любой рисунок; иначе только свой и удалённый им самим.
	Admin bool
	// AnyWorld — консоль: без проверки мира; иначе рисунок должен быть в ServerID/BackendID/DimensionID.
	AnyWorld             bool
	ServerID             int64
	BackendID            int64
	DimensionID          string
	MaxDrawingsPerPlayer int
	MaxTexelsPerPlayer   int64
	MaxBytesPerPlayer    int64
	MaxLayersPerFace     int
	MaxLayersPerBlock    int
}

// RestoreDrawingResult — восстановленный рисунок (drawing_id и seq исходные) с мирами для рассылки.
type RestoreDrawingResult struct {
	DrawingID    int64
	Seq          int64
	AuthorName   string
	ServerID     int64
	BackendID    int64
	DimensionID  string
	StoredLayers []StoredLayer
}

// RestoreDrawing снимает soft-delete, сохраняя drawing_id и место в стеке (seq). Не даёт превысить квоты
// автора и лимит слоёв на поверхности — тогда возвращает понятную причину и ничего не меняет.
func (s *Store) RestoreDrawing(ctx context.Context, p RestoreDrawingParams) (RestoreDrawingResult, error) {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return RestoreDrawingResult{}, err
	}
	defer func() { _ = tx.Rollback() }()

	var r RestoreDrawingResult
	var authorUUID, deletedBy string
	var deletedAt sql.NullInt64
	var opaque, storedBytes int64
	err = tx.QueryRowContext(ctx, `
		SELECT seq, author_uuid, author_name, COALESCE(deleted_by, ''), deleted_at, server_id, backend_id, dimension_id, opaque_texels, stored_bytes
		FROM drawings WHERE id = ?
	`, p.DrawingID).Scan(&r.Seq, &authorUUID, &r.AuthorName, &deletedBy, &deletedAt, &r.ServerID, &r.BackendID, &r.DimensionID, &opaque, &storedBytes)
	if errors.Is(err, sql.ErrNoRows) {
		return RestoreDrawingResult{}, ErrDrawingNotFound
	}
	if err != nil {
		return RestoreDrawingResult{}, err
	}
	if !p.AnyWorld && (r.ServerID != p.ServerID || r.BackendID != p.BackendID || r.DimensionID != p.DimensionID) {
		return RestoreDrawingResult{}, ErrDrawingNotFound
	}
	if !deletedAt.Valid {
		return RestoreDrawingResult{}, ErrNotDeleted
	}
	if !p.Admin && (authorUUID != p.RequesterUUID || deletedBy != p.RequesterUUID) {
		// После удаления админом игрок свой рисунок не вернёт.
		return RestoreDrawingResult{}, ErrRestoreForbidden
	}
	r.DrawingID = p.DrawingID

	if err := checkPlayerQuotaTx(ctx, tx, authorUUID, p.DrawingID, 1, opaque, storedBytes,
		p.MaxDrawingsPerPlayer, p.MaxTexelsPerPlayer, p.MaxBytesPerPlayer); err != nil {
		return RestoreDrawingResult{}, err
	}

	layerRows, err := tx.QueryContext(ctx, `
		SELECT
			l.drawing_id, d.seq, d.author_uuid, d.author_name, d.created_at,
			l.block_x, l.block_y, l.block_z, l.surface_id, l.face, l.quad_verts,
			l.chunk_x, l.chunk_z, l.texel_format, l.width, l.height, l.texels, l.block_hash
		FROM layers l INNER JOIN drawings d ON d.id = l.drawing_id
		WHERE l.drawing_id = ?
		ORDER BY l.block_x, l.block_y, l.block_z, l.surface_id
	`, p.DrawingID)
	if err != nil {
		return RestoreDrawingResult{}, err
	}
	r.StoredLayers, _, err = scanStoredLayers(layerRows, 0)
	_ = layerRows.Close()
	if err != nil {
		return RestoreDrawingResult{}, err
	}

	restoreInputs := make([]LayerInput, len(r.StoredLayers))
	for i, sl := range r.StoredLayers {
		restoreInputs[i] = LayerInput{
			BlockX: sl.BlockX, BlockY: sl.BlockY, BlockZ: sl.BlockZ,
			SurfaceID: sl.SurfaceID, Face: sl.Face, QuadVerts: sl.QuadVerts,
		}
	}
	if err := checkPlacementLimitsTx(ctx, tx, p.DrawingID, r.ServerID, r.BackendID, r.DimensionID,
		restoreInputs, p.MaxLayersPerFace, p.MaxLayersPerBlock); err != nil {
		return RestoreDrawingResult{}, err
	}

	if _, err := tx.ExecContext(ctx, `UPDATE drawings SET deleted_at = NULL, deleted_by = NULL WHERE id = ?`, p.DrawingID); err != nil {
		return RestoreDrawingResult{}, err
	}
	if err := tx.Commit(); err != nil {
		return RestoreDrawingResult{}, err
	}
	return r, nil
}
