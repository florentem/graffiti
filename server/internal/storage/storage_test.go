package storage

import (
	"bytes"
	"compress/zlib"
	"context"
	"errors"
	"io"
	"path/filepath"
	"strings"
	"testing"
)

func makeCompressedRGBA(res int, alpha byte, nonBinary bool) []byte {
	raw := make([]byte, res*res*4)
	for i := 0; i < len(raw); i += 4 {
		// GRASS HIGH (0x7FB238 * 255 / 255 = 127, 178, 56).
		raw[i] = 127
		raw[i+1] = 178
		raw[i+2] = 56
		raw[i+3] = alpha
	}
	if nonBinary && len(raw) >= 4 {
		raw[3] = 127
	}
	var b bytes.Buffer
	zw := zlib.NewWriter(&b)
	_, _ = zw.Write(raw)
	_ = zw.Close()
	return b.Bytes()
}

func TestMigrationsAndIndexes(t *testing.T) {
	ctx := context.Background()
	st, err := Open(ctx, filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	defer func() { _ = st.Close() }()

	var ver int
	if err := st.db.QueryRowContext(ctx, `SELECT MAX(version) FROM schema_version`).Scan(&ver); err != nil {
		t.Fatalf("query schema_version: %v", err)
	}
	if ver != 3 {
		t.Fatalf("ожидалась версия схемы 3, получено %d", ver)
	}

	// Проверяем, что выборка по author_uuid использует индекс idx_drawings_author_uuid.
	rows, err := st.db.QueryContext(ctx, `EXPLAIN QUERY PLAN SELECT id FROM drawings WHERE author_uuid = 'u1' AND deleted_at IS NULL`)
	if err != nil {
		t.Fatalf("EXPLAIN author_uuid: %v", err)
	}
	defer func() { _ = rows.Close() }()
	var plan strings.Builder
	for rows.Next() {
		var a, b, c int
		var detail string
		_ = rows.Scan(&a, &b, &c, &detail)
		plan.WriteString(detail)
	}
	if !strings.Contains(plan.String(), "idx_drawings_author_uuid") {
		t.Fatalf("ожидалось использование idx_drawings_author_uuid, план: %s", plan.String())
	}
}

func TestPaperPerDimensionExternalWorldIDAndMultiverse(t *testing.T) {
	ctx := context.Background()
	st, err := Open(ctx, filepath.Join(t.TempDir(), "paper.db"))
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	defer func() { _ = st.Close() }()

	// Overworld на Paper (preferDefaultWorld=false) -> новый backend B1.
	overRes, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName:        "paper-net",
		DimensionID:       "minecraft:overworld",
		BiomeZoomSeed:     424242,
		ExternalWorldID:   "xaero:101",
		ViaLogin:          true,
		MatchThreshold:    10,
		MismatchThreshold: 100,
	})
	if err != nil {
		t.Fatalf("overworld resolve: %v", err)
	}

	// Игрок заходит в Nether (Respawn на том же бэкенде, другой externalWorldId=102) -> должен остаться на B1!
	netherRes, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName:        "paper-net",
		DimensionID:       "minecraft:the_nether",
		BiomeZoomSeed:     424242,
		ExternalWorldID:   "xaero:102",
		ViaLogin:          false,
		PreviousBackendID: overRes.BackendID,
		MatchThreshold:    10,
		MismatchThreshold: 100,
	})
	if err != nil {
		t.Fatalf("nether resolve: %v", err)
	}
	if netherRes.BackendID != overRes.BackendID {
		t.Fatalf("Nether с отдельным externalWorldId расколол бэкенд: over=%d nether=%d", overRes.BackendID, netherRes.BackendID)
	}

	// Второй мир того же измерения minecraft:overworld (Multiverse resource_world, extId=104) -> должен получить отдельный backend B2!
	resWorld, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName:        "paper-net",
		DimensionID:       "minecraft:overworld",
		BiomeZoomSeed:     424242,
		ExternalWorldID:   "xaero:104",
		ViaLogin:          false,
		PreviousBackendID: overRes.BackendID,
		MatchThreshold:    10,
		MismatchThreshold: 100,
	})
	if err != nil {
		t.Fatalf("resource world resolve: %v", err)
	}
	if resWorld.BackendID == overRes.BackendID {
		t.Fatalf("второй Overworld (Multiverse) должен был получить отдельный backend_id, но остался %d", resWorld.BackendID)
	}
}

func TestFingerprintConflictSplitAndReservedLowEntropy(t *testing.T) {
	ctx := context.Background()
	st, err := Open(ctx, filepath.Join(t.TempDir(), "fp.db"))
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	defer func() { _ = st.Close() }()

	// Доверенный инициализатор (админ) записывает отпечатки первого мира без externalWorldId.
	var fps1 []ChunkFingerprint
	for i := int32(0); i < 15; i++ {
		fps1 = append(fps1, ChunkFingerprint{ChunkX: i, ChunkZ: 0, Hash: int64(1000 + i)})
	}
	res1, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName:        "proxy",
		DimensionID:       "minecraft:overworld",
		BiomeZoomSeed:     777,
		ViaLogin:          true,
		Fingerprints:      fps1,
		MatchThreshold:    10,
		MismatchThreshold: 5,
		TrustedWriter:     true,
	})
	if err != nil {
		t.Fatalf("res1: %v", err)
	}

	// Low-entropy отпечатки (1) и unknown (0) НЕ должны конфликтовать с существующим бэкендом.
	var lowEntropy []ChunkFingerprint
	for i := int32(0); i < 15; i++ {
		lowEntropy = append(lowEntropy, ChunkFingerprint{ChunkX: i, ChunkZ: 0, Hash: 1})
	}
	resLow, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName:        "proxy",
		DimensionID:       "minecraft:overworld",
		BiomeZoomSeed:     777,
		ViaLogin:          true,
		Fingerprints:      lowEntropy,
		MatchThreshold:    10,
		MismatchThreshold: 5,
		TrustedWriter:     true,
	})
	if err != nil {
		t.Fatalf("resLow: %v", err)
	}
	if resLow.BackendID != res1.BackendID {
		t.Fatalf("low-entropy (hash=1) не должен вызывать раскол: got %d want %d", resLow.BackendID, res1.BackendID)
	}

	// Другой мир с тем же biomeZoomSeed и конфликтующими чанками (при подтверждении админом) -> отделяется!
	var fps2 []ChunkFingerprint
	for i := int32(0); i < 10; i++ {
		fps2 = append(fps2, ChunkFingerprint{ChunkX: i, ChunkZ: 0, Hash: int64(9000 + i)})
	}
	res2, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName:        "proxy",
		DimensionID:       "minecraft:overworld",
		BiomeZoomSeed:     777,
		ViaLogin:          true,
		Fingerprints:      fps2,
		MatchThreshold:    10,
		MismatchThreshold: 5,
		TrustedWriter:     true,
	})
	if err != nil {
		t.Fatalf("res2: %v", err)
	}
	if res2.BackendID == res1.BackendID {
		t.Fatalf("ожидался новый backend при конфликте отпечатков, но остался %d", res1.BackendID)
	}
}

func TestCreateDrawingValidationLimitsAndMerge(t *testing.T) {
	ctx := context.Background()
	st, err := Open(ctx, filepath.Join(t.TempDir(), "drawings.db"))
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	defer func() { _ = st.Close() }()

	wctx1, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName:        "srv",
		DimensionID:       "minecraft:overworld",
		BiomeZoomSeed:     1,
		MatchThreshold:    10,
		MismatchThreshold: 100,
	})
	if err != nil {
		t.Fatalf("wctx1: %v", err)
	}

	// Отклонение полупрозрачной альфы (127).
	_, err = st.CreateDrawing(ctx, CreateDrawingParams{
		AuthorUUID:           "11111111-1111-1111-1111-111111111111",
		AuthorName:           "Alex",
		ServerID:             wctx1.ServerID,
		BackendID:            wctx1.BackendID,
		DimensionID:          wctx1.DimensionID,
		MaxLayersPerDrawing:  10,
		MaxTexelsPerDrawing:  10000,
		MaxDrawingsPerPlayer: 10,
		MaxTexelsPerPlayer:   100000,
		MaxLayersPerFace:     8,
		MinResolution:        1,
		MaxResolution:        64,
		Layers: []LayerInput{{
			BlockX: 10, BlockY: 64, BlockZ: -5, SurfaceID: 0, Face: 2,
			QuadVerts:   MakeUnitFaceQuadVerts(2),
			TexelFormat: TexelFormatRGBA8BinaryAlpha, Width: 16, Height: 16, BlockHash: 99,
			Texels: makeCompressedRGBA(16, 255, true),
		}},
	})
	if !errors.Is(err, ErrInvalidLayerData) {
		t.Fatalf("ожидалась ErrInvalidLayerData при альфе=127, получено %v", err)
	}

	// Создаём 8 слоёв на одну грань, 9-й должен быть отклонён.
	validBlob := makeCompressedRGBA(16, 255, false)
	for i := 0; i < 8; i++ {
		res, err := st.CreateDrawing(ctx, CreateDrawingParams{
			AuthorUUID:           "11111111-1111-1111-1111-111111111111",
			AuthorName:           "Alex",
			ServerID:             wctx1.ServerID,
			BackendID:            wctx1.BackendID,
			DimensionID:          wctx1.DimensionID,
			MaxLayersPerDrawing:  10,
			MaxTexelsPerDrawing:  10000,
			MaxDrawingsPerPlayer: 20,
			MaxTexelsPerPlayer:   100000,
			MaxLayersPerFace:     8,
			MinResolution:        1,
			MaxResolution:        64,
			Layers: []LayerInput{{
				BlockX: -1, BlockY: 64, BlockZ: -1, SurfaceID: 1, Face: 1,
				QuadVerts:   MakeUnitFaceQuadVerts(1),
				TexelFormat: TexelFormatRGBA8BinaryAlpha, Width: 16, Height: 16, BlockHash: 555,
				Texels: validBlob,
			}},
		})
		if err != nil {
			t.Fatalf("CreateDrawing #%d: %v", i, err)
		}
		if res.Seq != int64(i+1) {
			t.Fatalf("ожидался seq=%d, получено %d", i+1, res.Seq)
		}
	}

	_, err = st.CreateDrawing(ctx, CreateDrawingParams{
		AuthorUUID:           "11111111-1111-1111-1111-111111111111",
		AuthorName:           "Alex",
		ServerID:             wctx1.ServerID,
		BackendID:            wctx1.BackendID,
		DimensionID:          wctx1.DimensionID,
		MaxLayersPerDrawing:  10,
		MaxTexelsPerDrawing:  10000,
		MaxDrawingsPerPlayer: 20,
		MaxTexelsPerPlayer:   100000,
		MaxLayersPerFace:     8,
		MinResolution:        1,
		MaxResolution:        64,
		Layers: []LayerInput{{
			BlockX: -1, BlockY: 64, BlockZ: -1, SurfaceID: 1, Face: 1,
			QuadVerts:   MakeUnitFaceQuadVerts(1),
			TexelFormat: TexelFormatRGBA8BinaryAlpha, Width: 16, Height: 16, BlockHash: 555,
			Texels: validBlob,
		}},
	})
	if !errors.Is(err, ErrLimitLayersPerFace) {
		t.Fatalf("ожидалась ErrLimitLayersPerFace на 9-м слое, получено %v", err)
	}

	// Запрос по чанку (-1 >> 4 == -1).
	layers, err := st.QueryLayersInChunks(ctx, wctx1.ServerID, wctx1.BackendID, wctx1.DimensionID, -1, -1, -1, -1)
	if err != nil || len(layers) != 8 {
		t.Fatalf("QueryLayersInChunks: len=%d err=%v", len(layers), err)
	}

	// Создаём второй бэкенд, рисуем там и объединяем его в первый.
	wctx2, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName:        "srv",
		DimensionID:       "minecraft:overworld",
		BiomeZoomSeed:     2,
		MatchThreshold:    10,
		MismatchThreshold: 100,
	})
	if err != nil {
		t.Fatalf("wctx2: %v", err)
	}
	_, err = st.CreateDrawing(ctx, CreateDrawingParams{
		AuthorUUID:           "22222222-2222-2222-2222-222222222222",
		AuthorName:           "Steve",
		ServerID:             wctx2.ServerID,
		BackendID:            wctx2.BackendID,
		DimensionID:          wctx2.DimensionID,
		MaxLayersPerDrawing:  10,
		MaxTexelsPerDrawing:  10000,
		MaxDrawingsPerPlayer: 20,
		MaxTexelsPerPlayer:   100000,
		MaxLayersPerFace:     8,
		MinResolution:        1,
		MaxResolution:        64,
		Layers: []LayerInput{{
			BlockX: 5, BlockY: 70, BlockZ: 5, SurfaceID: 0, Face: 0,
			QuadVerts:   MakeUnitFaceQuadVerts(0),
			TexelFormat: TexelFormatRGBA8BinaryAlpha, Width: 16, Height: 16, BlockHash: 777,
			Texels: validBlob,
		}},
	})
	if err != nil {
		t.Fatalf("CreateDrawing wctx2: %v", err)
	}

	moved, err := st.MergeBackends(ctx, wctx2.BackendID, wctx1.BackendID)
	if err != nil || moved != 1 {
		t.Fatalf("MergeBackends: moved=%d err=%v", moved, err)
	}
	mergedLayers, err := st.QueryLayersInChunks(ctx, wctx1.ServerID, wctx1.BackendID, wctx1.DimensionID, -1, 1, -1, 1)
	if err != nil || len(mergedLayers) != 9 {
		t.Fatalf("после merge ожидалось 9 слоёв, получено %d (err=%v)", len(mergedLayers), err)
	}
	if mergedLayers[8].Seq != 9 {
		t.Fatalf("ожидался перенумерованный seq=9, получено %d", mergedLayers[8].Seq)
	}
}

func TestExternalWorldIDAliasBySeedAndChunkMatch(t *testing.T) {
	ctx := context.Background()
	st, err := Open(ctx, filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	defer func() { _ = st.Close() }()

	fps := make([]ChunkFingerprint, 0, 15)
	for i := 0; i < 15; i++ {
		fps = append(fps, ChunkFingerprint{ChunkX: int32(i), ChunkZ: int32(i * 2), Hash: int64(5000 + i)})
	}

	first, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName:        "pepeland",
		DimensionID:       "minecraft:overworld",
		BiomeZoomSeed:     424242,
		ExternalWorldID:   "worldinfo:594479898",
		ViaLogin:          true,
		Fingerprints:      fps,
		MatchThreshold:    10,
		MismatchThreshold: 100,
		TrustedWriter:     true,
	})
	if err != nil {
		t.Fatalf("first ResolveWorldContext: %v", err)
	}

	// Второй игрок (или апгрейд) приходит в тот же мир по каналу xaero с другим внешним ID,
	// но тем же biomeZoomSeed и совпадающими отпечатками чанков.
	second, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName:        "pepeland",
		DimensionID:       "minecraft:overworld",
		BiomeZoomSeed:     424242,
		ExternalWorldID:   "xaero:-696316760",
		ViaLogin:          true,
		Fingerprints:      fps,
		MatchThreshold:    10,
		MismatchThreshold: 100,
	})
	if err != nil {
		t.Fatalf("second ResolveWorldContext: %v", err)
	}
	if second.BackendID != first.BackendID {
		t.Fatalf("ожидалось объединение алиасов worldinfo/xaero в один backend_id=%d, получено %d (%s)",
			first.BackendID, second.BackendID, second.ResolutionMethod)
	}
	if second.ResolutionMethod != "external_id_seed_chunk_alias" {
		t.Fatalf("ожидался метод external_id_seed_chunk_alias, получено %s", second.ResolutionMethod)
	}
}

func TestNonCubeModelSurfacesSlabAndFence(t *testing.T) {
	ctx := context.Background()
	st, err := Open(ctx, filepath.Join(t.TempDir(), "test_models.db"))
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	defer func() { _ = st.Close() }()

	wctx, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName:        "pepeland",
		DimensionID:       "minecraft:overworld",
		BiomeZoomSeed:     101,
		MatchThreshold:    10,
		MismatchThreshold: 100,
	})
	if err != nil {
		t.Fatalf("ResolveWorldContext: %v", err)
	}

	makeRect := func(w, h int) []byte {
		raw := make([]byte, w*h*4)
		// FIRE HIGH (255, 0, 0) — разрешённый мапарт-цвет.
		raw[0] = 255
		raw[1] = 0
		raw[2] = 0
		raw[3] = 255
		var buf bytes.Buffer
		zw := zlib.NewWriter(&buf)
		_, _ = zw.Write(raw)
		_ = zw.Close()
		return buf.Bytes()
	}

	slabBlob := makeRect(16, 8)
	fenceBlob := makeRect(4, 16)
	res, err := st.CreateDrawing(ctx, CreateDrawingParams{
		AuthorUUID:           "11111111-1111-1111-1111-111111111111",
		AuthorName:           "Alex",
		ServerID:             wctx.ServerID,
		BackendID:            wctx.BackendID,
		DimensionID:          wctx.DimensionID,
		MaxLayersPerDrawing:  10,
		MaxTexelsPerDrawing:  10000,
		MaxDrawingsPerPlayer: 20,
		MaxTexelsPerPlayer:   100000,
		MaxLayersPerFace:     8,
		MinResolution:        1,
		MaxResolution:        64,
		Layers: []LayerInput{
			{
				BlockX: 12, BlockY: 65, BlockZ: -8, SurfaceID: 0, Face: 2,
				QuadVerts:   MakeUnitFaceQuadVerts(2),
				TexelFormat: TexelFormatRGBA8BinaryAlpha, Width: 16, Height: 8, BlockHash: 9001,
				Texels: slabBlob,
			},
			{
				BlockX: 12, BlockY: 65, BlockZ: -8, SurfaceID: 3, Face: 2,
				QuadVerts:   MakeUnitFaceQuadVerts(2),
				TexelFormat: TexelFormatRGBA8BinaryAlpha, Width: 4, Height: 16, BlockHash: 9001,
				Texels: fenceBlob,
			},
		},
	})
	if err != nil {
		t.Fatalf("CreateDrawing multi-surface: %v", err)
	}
	if len(res.StoredLayers) != 2 {
		t.Fatalf("ожидалось 2 поверхности модели в одном блоке, получено %d", len(res.StoredLayers))
	}

	// Проверяем, что 4-й недоступный тон мапартов (135/255) и произвольный RGB-цвет отклоняются.
	invalidColors := [][3]byte{
		{uint8((0x7F * 135) / 255), uint8((0xB2 * 135) / 255), uint8((0x38 * 135) / 255)}, // GRASS LOWEST (4-й тон!)
		{12, 34, 56}, // произвольный RGB вне палитры
	}
	for _, rgb := range invalidColors {
		raw := make([]byte, 16*16*4)
		raw[0], raw[1], raw[2], raw[3] = rgb[0], rgb[1], rgb[2], 255
		var b bytes.Buffer
		zw := zlib.NewWriter(&b)
		_, _ = zw.Write(raw)
		_ = zw.Close()
		_, err := st.CreateDrawing(ctx, CreateDrawingParams{
			AuthorUUID: "11111111-1111-1111-1111-111111111111", AuthorName: "Alex",
			ServerID: wctx.ServerID, BackendID: wctx.BackendID, DimensionID: wctx.DimensionID,
			MaxLayersPerDrawing: 10, MaxTexelsPerDrawing: 10000, MaxDrawingsPerPlayer: 20, MaxTexelsPerPlayer: 100000,
			MaxLayersPerFace: 8, MinResolution: 1, MaxResolution: 64,
			Layers: []LayerInput{{
				BlockX: 1, BlockY: 64, BlockZ: 1, SurfaceID: 0, Face: 2,
				QuadVerts: MakeUnitFaceQuadVerts(2), TexelFormat: TexelFormatRGBA8BinaryAlpha,
				Width: 16, Height: 16, BlockHash: 1, Texels: b.Bytes(),
			}},
		})
		if !errors.Is(err, ErrInvalidLayerData) {
			t.Fatalf("ожидалась ErrInvalidLayerData для запрещённого цвета %v, получено %v", rgb, err)
		}
	}
}

func TestDeleteDrawingSoftDeletesAllLayersAndFreesQuotas(t *testing.T) {
	ctx := context.Background()
	st, err := Open(ctx, filepath.Join(t.TempDir(), "delete.db"))
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	defer func() { _ = st.Close() }()

	wctx, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName:        "srv",
		DimensionID:       "minecraft:overworld",
		BiomeZoomSeed:     42,
		MatchThreshold:    10,
		MismatchThreshold: 100,
	})
	if err != nil {
		t.Fatalf("ResolveWorldContext: %v", err)
	}

	blob := makeCompressedRGBA(16, 255, false)
	created, err := st.CreateDrawing(ctx, CreateDrawingParams{
		AuthorUUID:           "11111111-1111-1111-1111-111111111111",
		AuthorName:           "Alex",
		ServerID:             wctx.ServerID,
		BackendID:            wctx.BackendID,
		DimensionID:          wctx.DimensionID,
		MaxLayersPerDrawing:  10,
		MaxTexelsPerDrawing:  10000,
		MaxDrawingsPerPlayer: 1,
		MaxTexelsPerPlayer:   1000,
		MaxLayersPerFace:     1,
		MinResolution:        1,
		MaxResolution:        64,
		Layers: []LayerInput{
			{
				BlockX: 1, BlockY: 64, BlockZ: 1, SurfaceID: 0, Face: 2,
				QuadVerts: MakeUnitFaceQuadVerts(2), TexelFormat: TexelFormatRGBA8BinaryAlpha,
				Width: 16, Height: 16, BlockHash: 1, Texels: blob,
			},
			{
				BlockX: 2, BlockY: 64, BlockZ: 1, SurfaceID: 0, Face: 2,
				QuadVerts: MakeUnitFaceQuadVerts(2), TexelFormat: TexelFormatRGBA8BinaryAlpha,
				Width: 16, Height: 16, BlockHash: 1, Texels: blob,
			},
		},
	})
	if err != nil {
		t.Fatalf("CreateDrawing: %v", err)
	}

	// Повторная попытка создания до удаления упирается в лимит MaxDrawingsPerPlayer=1.
	_, err = st.CreateDrawing(ctx, CreateDrawingParams{
		AuthorUUID: "11111111-1111-1111-1111-111111111111", AuthorName: "Alex",
		ServerID: wctx.ServerID, BackendID: wctx.BackendID, DimensionID: wctx.DimensionID,
		MaxLayersPerDrawing: 10, MaxTexelsPerDrawing: 10000, MaxDrawingsPerPlayer: 1, MaxTexelsPerPlayer: 1000,
		MaxLayersPerFace: 1, MinResolution: 1, MaxResolution: 64,
		Layers: []LayerInput{{
			BlockX: 1, BlockY: 64, BlockZ: 1, SurfaceID: 0, Face: 2,
			QuadVerts: MakeUnitFaceQuadVerts(2), TexelFormat: TexelFormatRGBA8BinaryAlpha,
			Width: 16, Height: 16, BlockHash: 1, Texels: blob,
		}},
	})
	if !errors.Is(err, ErrLimitDrawings) {
		t.Fatalf("ожидалась ErrLimitDrawings, получено %v", err)
	}

	// Удаление в чужом измерении не должно находить рисунок.
	if _, err := st.DeleteDrawing(ctx, created.DrawingID, "99999999-9999-9999-9999-999999999999", true, wctx.ServerID, wctx.BackendID, "minecraft:the_nether"); !errors.Is(err, ErrDrawingNotFound) {
		t.Fatalf("ожидалась ErrDrawingNotFound в чужом измерении, получено %v", err)
	}

	// Non-admin cannot delete another player's drawing.
	if _, err := st.DeleteDrawing(ctx, created.DrawingID, "99999999-9999-9999-9999-999999999999", false, wctx.ServerID, wctx.BackendID, wctx.DimensionID); !errors.Is(err, ErrDeleteForbidden) {
		t.Fatalf("expected ErrDeleteForbidden for non-owner non-admin, got %v", err)
	}

	// Author can self-delete their own drawing when allowAnyAuthor=false.
	selfDelRes, err := st.DeleteDrawing(ctx, created.DrawingID, "11111111-1111-1111-1111-111111111111", false, wctx.ServerID, wctx.BackendID, wctx.DimensionID)
	if err != nil {
		t.Fatalf("self DeleteDrawing: %v", err)
	}
	if selfDelRes.DrawingID != created.DrawingID || selfDelRes.AuthorName != "Alex" {
		t.Fatalf("unexpected self DeleteDrawingResult: %+v", selfDelRes)
	}

	// Повторное удаление возвращает ErrDrawingNotFound.
	if _, err := st.DeleteDrawing(ctx, created.DrawingID, "99999999-9999-9999-9999-999999999999", true, wctx.ServerID, wctx.BackendID, wctx.DimensionID); !errors.Is(err, ErrDrawingNotFound) {
		t.Fatalf("ожидалась ErrDrawingNotFound при повторном удалении, получено %v", err)
	}

	active, err := st.QueryLayersInChunks(ctx, wctx.ServerID, wctx.BackendID, wctx.DimensionID, 0, 0, 0, 0)
	if err != nil || len(active) != 0 {
		t.Fatalf("после удаления слоёв не должно остаться, len=%d err=%v", len(active), err)
	}

	// Лимит и грань освобождены; админ также может удалить чужой рисунок (allowAnyAuthor=true).
	recreated, err := st.CreateDrawing(ctx, CreateDrawingParams{
		AuthorUUID: "11111111-1111-1111-1111-111111111111", AuthorName: "Alex",
		ServerID: wctx.ServerID, BackendID: wctx.BackendID, DimensionID: wctx.DimensionID,
		MaxLayersPerDrawing: 10, MaxTexelsPerDrawing: 10000, MaxDrawingsPerPlayer: 1, MaxTexelsPerPlayer: 1000,
		MaxLayersPerFace: 1, MinResolution: 1, MaxResolution: 64,
		Layers: []LayerInput{{
			BlockX: 1, BlockY: 64, BlockZ: 1, SurfaceID: 0, Face: 2,
			QuadVerts: MakeUnitFaceQuadVerts(2), TexelFormat: TexelFormatRGBA8BinaryAlpha,
			Width: 16, Height: 16, BlockHash: 1, Texels: blob,
		}},
	})
	if err != nil || recreated.Seq != 2 {
		t.Fatalf("после удаления должен создаться seq=2 без конфликта: res=%+v err=%v", recreated, err)
	}

	adminDelRes, err := st.DeleteDrawing(ctx, recreated.DrawingID, "99999999-9999-9999-9999-999999999999", true, wctx.ServerID, wctx.BackendID, wctx.DimensionID)
	if err != nil || adminDelRes.DrawingID != recreated.DrawingID {
		t.Fatalf("admin DeleteDrawing failed: res=%+v err=%v", adminDelRes, err)
	}
}

func TestServerRecompressesUncompressedTexels(t *testing.T) {
	ctx := context.Background()
	st, err := Open(ctx, filepath.Join(t.TempDir(), "recompress.db"))
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	defer func() { _ = st.Close() }()

	wctx, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName: "srv", DimensionID: "minecraft:overworld", BiomeZoomSeed: 1,
		MatchThreshold: 10, MismatchThreshold: 100, TrustedWriter: true,
	})
	if err != nil {
		t.Fatalf("ResolveWorldContext: %v", err)
	}

	raw := make([]byte, 64*64*4)
	for i := 0; i < len(raw); i += 4 {
		raw[i], raw[i+1], raw[i+2], raw[i+3] = 127, 178, 56, 255
	}
	var storedBuf bytes.Buffer
	zw, err := zlib.NewWriterLevel(&storedBuf, zlib.NoCompression)
	if err != nil {
		t.Fatalf("zlib.NewWriterLevel: %v", err)
	}
	_, _ = zw.Write(raw)
	_ = zw.Close()
	if storedBuf.Len() < 16000 {
		t.Fatalf("expected uncompressed stored zlib block >=16KB, got %d", storedBuf.Len())
	}

	res, err := st.CreateDrawing(ctx, CreateDrawingParams{
		AuthorUUID: "11111111-1111-1111-1111-111111111111", AuthorName: "Alex",
		ServerID: wctx.ServerID, BackendID: wctx.BackendID, DimensionID: wctx.DimensionID,
		MaxLayersPerDrawing: 10, MaxTexelsPerDrawing: 10000, MaxDrawingsPerPlayer: 10, MaxTexelsPerPlayer: 100000,
		MaxLayersPerFace: 8, MaxLayersPerBlock: 24, MinResolution: 1, MaxResolution: 64,
		Layers: []LayerInput{{
			BlockX: 1, BlockY: 64, BlockZ: 1, SurfaceID: 0, Face: 2,
			QuadVerts: MakeUnitFaceQuadVerts(2), TexelFormat: TexelFormatRGBA8BinaryAlpha,
			Width: 64, Height: 64, BlockHash: 1, Texels: storedBuf.Bytes(),
		}},
	})
	if err != nil {
		t.Fatalf("CreateDrawing: %v", err)
	}
	if len(res.StoredLayers[0].Texels) >= 512 {
		t.Fatalf("expected server to recompress uniform 64x64 texels below 512 bytes, got %d", len(res.StoredLayers[0].Texels))
	}
}

func TestBlockLayerLimitAndQuadReuseDefense(t *testing.T) {
	ctx := context.Background()
	st, err := Open(ctx, filepath.Join(t.TempDir(), "blocklimit.db"))
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	defer func() { _ = st.Close() }()

	wctx, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName: "srv", DimensionID: "minecraft:overworld", BiomeZoomSeed: 2,
		MatchThreshold: 10, MismatchThreshold: 100, TrustedWriter: true,
	})
	if err != nil {
		t.Fatalf("ResolveWorldContext: %v", err)
	}
	blob := makeCompressedRGBA(16, 255, false)

	// 1. Попытка обойти MaxLayersPerFace=2 через разные surface_id и тот же quad (с лёгким джиттером) должна падать на 3-м слое.
	_, err = st.CreateDrawing(ctx, CreateDrawingParams{
		AuthorUUID: "11111111-1111-1111-1111-111111111111", AuthorName: "Alex",
		ServerID: wctx.ServerID, BackendID: wctx.BackendID, DimensionID: wctx.DimensionID,
		MaxLayersPerDrawing: 30, MaxTexelsPerDrawing: 100000, MaxDrawingsPerPlayer: 20, MaxTexelsPerPlayer: 200000,
		MaxLayersPerFace: 2, MaxLayersPerBlock: 24, MinResolution: 1, MaxResolution: 64,
		Layers: []LayerInput{
			{BlockX: 5, BlockY: 64, BlockZ: 5, SurfaceID: 0, Face: 2, QuadVerts: MakeUnitFaceQuadVerts(2), TexelFormat: TexelFormatRGBA8BinaryAlpha, Width: 16, Height: 16, BlockHash: 1, Texels: blob},
			{BlockX: 5, BlockY: 64, BlockZ: 5, SurfaceID: 1, Face: 2, QuadVerts: MakeUnitFaceQuadVerts(2), TexelFormat: TexelFormatRGBA8BinaryAlpha, Width: 16, Height: 16, BlockHash: 1, Texels: blob},
			{BlockX: 5, BlockY: 64, BlockZ: 5, SurfaceID: 2, Face: 2, QuadVerts: MakeUnitFaceQuadVerts(2), TexelFormat: TexelFormatRGBA8BinaryAlpha, Width: 16, Height: 16, BlockHash: 1, Texels: blob},
		},
	})
	if !errors.Is(err, ErrLimitLayersPerFace) {
		t.Fatalf("expected ErrLimitLayersPerFace when spoofing surface_id on same quad, got %v", err)
	}

	// 2. Разные грани (surface 0..5), но общий лимит на блок MaxLayersPerBlock=4 не должен пропускать 5 слоёв в одном блоке.
	var distinctFaces []LayerInput
	for f := uint8(0); f < 5; f++ {
		distinctFaces = append(distinctFaces, LayerInput{
			BlockX: 9, BlockY: 64, BlockZ: 9, SurfaceID: uint16(f), Face: f,
			QuadVerts: MakeUnitFaceQuadVerts(f), TexelFormat: TexelFormatRGBA8BinaryAlpha,
			Width: 16, Height: 16, BlockHash: 1, Texels: blob,
		})
	}
	_, err = st.CreateDrawing(ctx, CreateDrawingParams{
		AuthorUUID: "11111111-1111-1111-1111-111111111111", AuthorName: "Alex",
		ServerID: wctx.ServerID, BackendID: wctx.BackendID, DimensionID: wctx.DimensionID,
		MaxLayersPerDrawing: 30, MaxTexelsPerDrawing: 100000, MaxDrawingsPerPlayer: 20, MaxTexelsPerPlayer: 200000,
		MaxLayersPerFace: 2, MaxLayersPerBlock: 4, MinResolution: 1, MaxResolution: 64,
		Layers: distinctFaces,
	})
	if !errors.Is(err, ErrLimitLayersPerBlock) {
		t.Fatalf("expected ErrLimitLayersPerBlock for 5 layers on block with cap=4, got %v", err)
	}
}

func TestDeletedDrawingsRetentionByteQuotaAndPurge(t *testing.T) {
	ctx := context.Background()
	st, err := Open(ctx, filepath.Join(t.TempDir(), "quota.db"))
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	defer func() { _ = st.Close() }()

	wctx, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName: "srv", DimensionID: "minecraft:overworld", BiomeZoomSeed: 3,
		MatchThreshold: 10, MismatchThreshold: 100, TrustedWriter: true,
	})
	if err != nil {
		t.Fatalf("ResolveWorldContext: %v", err)
	}
	const alex = "11111111-1111-1111-1111-111111111111"
	const admin = "99999999-9999-9999-9999-999999999999"
	blob := makeCompressedRGBA(16, 255, false)

	// Цикл из 25 create/delete при MaxDrawingsPerPlayer=1 и корзине <=3 записей: в БД не должно копиться 25 рисунков.
	for i := 0; i < 25; i++ {
		cRes, err := st.CreateDrawing(ctx, CreateDrawingParams{
			AuthorUUID: alex, AuthorName: "Alex",
			ServerID: wctx.ServerID, BackendID: wctx.BackendID, DimensionID: wctx.DimensionID,
			MaxLayersPerDrawing: 10, MaxTexelsPerDrawing: 10000,
			MaxDrawingsPerPlayer: 1, MaxTexelsPerPlayer: 100000, MaxBytesPerPlayer: 64 * 1024,
			MaxLayersPerFace: 8, MaxLayersPerBlock: 24, MinResolution: 1, MaxResolution: 64,
			Layers: []LayerInput{{
				BlockX: 1, BlockY: 64, BlockZ: 1, SurfaceID: 0, Face: 2,
				QuadVerts: MakeUnitFaceQuadVerts(2), TexelFormat: TexelFormatRGBA8BinaryAlpha,
				Width: 16, Height: 16, BlockHash: 1, Texels: blob,
			}},
		})
		if err != nil {
			t.Fatalf("cycle %d CreateDrawing: %v", i, err)
		}
		if _, err := st.DeleteDrawingWithRetention(ctx, cRes.DrawingID, alex, false,
			wctx.ServerID, wctx.BackendID, wctx.DimensionID, 3, 16*1024, 0); err != nil {
			t.Fatalf("cycle %d DeleteDrawingWithRetention: %v", i, err)
		}
	}

	var drawingRows, layerRows int
	_ = st.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM drawings WHERE author_uuid = ?`, alex).Scan(&drawingRows)
	_ = st.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM layers`).Scan(&layerRows)
	if drawingRows != 3 || layerRows != 3 {
		t.Fatalf("expected FIFO trash cap to keep exactly 3 drawings/layers, got drawings=%d layers=%d", drawingRows, layerRows)
	}

	// Удаление активного рисунка освобождает активную квоту MaxBytesPerPlayer,
	// тогда как корзина отдельно ограничивается через DeleteDrawingWithRetention и TTL.
	resActive, err := st.CreateDrawing(ctx, CreateDrawingParams{
		AuthorUUID: alex, AuthorName: "Alex",
		ServerID: wctx.ServerID, BackendID: wctx.BackendID, DimensionID: wctx.DimensionID,
		MaxLayersPerDrawing: 10, MaxTexelsPerDrawing: 10000,
		MaxDrawingsPerPlayer: 2, MaxTexelsPerPlayer: 100000, MaxBytesPerPlayer: 1, // test lower byte limit after seeding
		MaxLayersPerFace: 8, MaxLayersPerBlock: 24, MinResolution: 1, MaxResolution: 64,
		Layers: []LayerInput{{
			BlockX: 2, BlockY: 64, BlockZ: 2, SurfaceID: 0, Face: 2,
			QuadVerts: MakeUnitFaceQuadVerts(2), TexelFormat: TexelFormatRGBA8BinaryAlpha,
			Width: 16, Height: 16, BlockHash: 1, Texels: blob,
		}},
	})
	if !errors.Is(err, ErrLimitBytes) {
		t.Fatalf("expected ErrLimitBytes for tiny active limit, got %v", err)
	}
	_ = resActive

	// Заполним квоту активных байтов ровно на 1 рисунок, затем удалим его и убедимся, что место освободилось сразу.
	resOne, err := st.CreateDrawing(ctx, CreateDrawingParams{
		AuthorUUID: alex, AuthorName: "Alex",
		ServerID: wctx.ServerID, BackendID: wctx.BackendID, DimensionID: wctx.DimensionID,
		MaxLayersPerDrawing: 10, MaxTexelsPerDrawing: 10000,
		MaxDrawingsPerPlayer: 5, MaxTexelsPerPlayer: 100000, MaxBytesPerPlayer: 256,
		MaxLayersPerFace: 8, MaxLayersPerBlock: 24, MinResolution: 1, MaxResolution: 64,
		Layers: []LayerInput{{
			BlockX: 2, BlockY: 64, BlockZ: 2, SurfaceID: 0, Face: 2,
			QuadVerts: MakeUnitFaceQuadVerts(2), TexelFormat: TexelFormatRGBA8BinaryAlpha,
			Width: 16, Height: 16, BlockHash: 1, Texels: blob,
		}},
	})
	if err != nil {
		t.Fatalf("CreateDrawing before quota free test: %v", err)
	}
	if _, err := st.CreateDrawing(ctx, CreateDrawingParams{
		AuthorUUID: alex, AuthorName: "Alex",
		ServerID: wctx.ServerID, BackendID: wctx.BackendID, DimensionID: wctx.DimensionID,
		MaxLayersPerDrawing: 10, MaxTexelsPerDrawing: 10000,
		MaxDrawingsPerPlayer: 5, MaxTexelsPerPlayer: 100000, MaxBytesPerPlayer: resOne.StoredBytes,
		MaxLayersPerFace: 8, MaxLayersPerBlock: 24, MinResolution: 1, MaxResolution: 64,
		Layers: []LayerInput{{
			BlockX: 3, BlockY: 64, BlockZ: 3, SurfaceID: 0, Face: 2,
			QuadVerts: MakeUnitFaceQuadVerts(2), TexelFormat: TexelFormatRGBA8BinaryAlpha,
			Width: 16, Height: 16, BlockHash: 1, Texels: blob,
		}},
	}); !errors.Is(err, ErrLimitBytes) {
		t.Fatalf("expected ErrLimitBytes at active quota limit, got %v", err)
	}
	if _, err := st.DeleteDrawingWithRetention(ctx, resOne.DrawingID, alex, false,
		wctx.ServerID, wctx.BackendID, wctx.DimensionID, 5, 16*1024, 0); err != nil {
		t.Fatalf("soft-delete active drawing: %v", err)
	}
	if _, err := st.CreateDrawing(ctx, CreateDrawingParams{
		AuthorUUID: alex, AuthorName: "Alex",
		ServerID: wctx.ServerID, BackendID: wctx.BackendID, DimensionID: wctx.DimensionID,
		MaxLayersPerDrawing: 10, MaxTexelsPerDrawing: 10000,
		MaxDrawingsPerPlayer: 5, MaxTexelsPerPlayer: 100000, MaxBytesPerPlayer: resOne.StoredBytes,
		MaxLayersPerFace: 8, MaxLayersPerBlock: 24, MinResolution: 1, MaxResolution: 64,
		Layers: []LayerInput{{
			BlockX: 3, BlockY: 64, BlockZ: 3, SurfaceID: 0, Face: 2,
			QuadVerts: MakeUnitFaceQuadVerts(2), TexelFormat: TexelFormatRGBA8BinaryAlpha,
			Width: 16, Height: 16, BlockHash: 1, Texels: blob,
		}},
	}); err != nil {
		t.Fatalf("expected CreateDrawing to succeed after deleting previous drawing freed MaxBytesPerPlayer, got %v", err)
	}

	// Состарим deleted_at и проверим PurgeExpiredDeletedDrawings.
	if _, err := st.db.ExecContext(ctx, `UPDATE drawings SET deleted_at = 1000 WHERE deleted_at IS NOT NULL`); err != nil {
		t.Fatalf("age deleted_at: %v", err)
	}
	purged, err := st.PurgeExpiredDeletedDrawings(ctx, 60*1000)
	if err != nil || purged != 4 {
		t.Fatalf("expected 4 purged expired drawings, got purged=%d err=%v", purged, err)
	}
	_ = st.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM layers WHERE drawing_id IN (SELECT id FROM drawings WHERE deleted_at IS NOT NULL)`).Scan(&layerRows)
	if layerRows != 0 {
		t.Fatalf("expected all expired layers deleted, remaining=%d", layerRows)
	}
}

func TestSingleUntrustedPlayerCannotPoisonOrSplitBackend(t *testing.T) {
	ctx := context.Background()
	st, err := Open(ctx, filepath.Join(t.TempDir(), "fp_poison.db"))
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	defer func() { _ = st.Close() }()

	// Сначала 2 честных игрока заходят и утверждают настоящие хэши спавна на B1.
	realFPs := make([]ChunkFingerprint, 0, 128)
	for i := int32(0); i < 128; i++ {
		realFPs = append(realFPs, ChunkFingerprint{ChunkX: i, ChunkZ: 0, Hash: int64(10000 + i)})
	}
	p1, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName: "smp", DimensionID: "minecraft:overworld", BiomeZoomSeed: 999,
		ViaLogin: true, Fingerprints: realFPs[:16], MatchThreshold: 10, MismatchThreshold: 100,
		PlayerUUID: "player-1", MinConsensus: 2,
	})
	if err != nil {
		t.Fatalf("p1 resolve: %v", err)
	}
	if _, _, _, err := st.RecordFingerprints(ctx, p1.ServerID, p1.BackendID, p1.DimensionID, 999, realFPs[:16], 0, 0, 10, 100, "player-2", false, 2); err != nil {
		t.Fatalf("p2 promote consensus: %v", err)
	}

	// Одинокий атакующий шлёт 128 фальшивых хэшей для чанков (1000..1127).
	fakeFPs := make([]ChunkFingerprint, 0, 128)
	for i := int32(1000); i < 1128; i++ {
		fakeFPs = append(fakeFPs, ChunkFingerprint{ChunkX: i, ChunkZ: 50, Hash: int64(777000 + i)})
	}
	attCtx, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName: "smp", DimensionID: "minecraft:overworld", BiomeZoomSeed: 999,
		ViaLogin: true, Fingerprints: fakeFPs[:32], MatchThreshold: 10, MismatchThreshold: 100,
		PlayerUUID: "attacker", MinConsensus: 2,
	})
	if err != nil {
		t.Fatalf("attacker resolve: %v", err)
	}
	attRec, _, _, err := st.RecordFingerprints(ctx, attCtx.ServerID, attCtx.BackendID, attCtx.DimensionID, 999, fakeFPs, 0, 0, 10, 100, "attacker", false, 2)
	if err != nil {
		t.Fatalf("attacker RecordFingerprints: %v", err)
	}
	if attRec.Rebound {
		t.Fatalf("single untrusted attacker must not trigger fingerprint split")
	}

	// В таблице canonical backend_fingerprints должны быть только 16 подтверждённых чанков (никаких фальшивых).
	var canonCount int
	_ = st.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM backend_fingerprints WHERE backend_id = ?`, p1.BackendID).Scan(&canonCount)
	if canonCount != 16 {
		t.Fatalf("expected exactly 16 canonical fingerprints, got %d (possible poisoning)", canonCount)
	}

	// Честный игрок приходит с настоящими хэшами тех же чанков (1000..1127) — не должен улетать на новый backend!
	honestReal := make([]ChunkFingerprint, 0, 128)
	for i := int32(1000); i < 1128; i++ {
		honestReal = append(honestReal, ChunkFingerprint{ChunkX: i, ChunkZ: 50, Hash: int64(200000 + i)})
	}
	honestRec, _, _, err := st.RecordFingerprints(ctx, p1.ServerID, p1.BackendID, p1.DimensionID, 999, honestReal, 0, 0, 10, 100, "honest-3", false, 2)
	if err != nil {
		t.Fatalf("honest RecordFingerprints: %v", err)
	}
	if honestRec.Rebound || honestRec.BackendID != p1.BackendID {
		t.Fatalf("honest player must remain on original backend %d, got %+v", p1.BackendID, honestRec)
	}

	// Даже если атакующий шлёт 128 фальшивок поверх известных спавновых чанков — сплита не происходит.
	bogusSpawn := make([]ChunkFingerprint, 0, 128)
	for i := int32(0); i < 128; i++ {
		bogusSpawn = append(bogusSpawn, ChunkFingerprint{ChunkX: i, ChunkZ: 0, Hash: int64(999900 + i)})
	}
	splitRes, _, _, err := st.RecordFingerprints(ctx, p1.ServerID, p1.BackendID, p1.DimensionID, 999, bogusSpawn, 0, 0, 10, 100, "attacker", false, 2)
	if err != nil {
		t.Fatalf("bogusSpawn RecordFingerprints: %v", err)
	}
	if splitRes.Rebound {
		t.Fatalf("untrusted single attacker must not split backend even on 128 spawn mismatches")
	}
	var backendCount int
	_ = st.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM backends WHERE server_id = ?`, p1.ServerID).Scan(&backendCount)
	if backendCount != 1 {
		t.Fatalf("expected still 1 backend, got %d", backendCount)
	}
}

func TestDecodedCanvasAreaCapRejectsTransparentLayerBomb(t *testing.T) {
	ctx := context.Background()
	st, err := Open(ctx, filepath.Join(t.TempDir(), "area-cap.db"))
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	defer func() { _ = st.Close() }()

	wctx, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName: "srv", DimensionID: "minecraft:overworld", BiomeZoomSeed: 1,
		MatchThreshold: 10, MismatchThreshold: 100, TrustedWriter: true,
	})
	if err != nil {
		t.Fatalf("ResolveWorldContext: %v", err)
	}

	// 70 layers x 64x64 with 1 valid opaque texel each (70 opaque << MaxTexelsPerDrawing=10000),
	// so every layer passes per-layer validation, while total decoded area = 286,720 > cap 262,144!
	rawSparse := make([]byte, 64*64*4)
	rawSparse[0], rawSparse[1], rawSparse[2], rawSparse[3] = 127, 178, 56, 255
	var sparseBuf bytes.Buffer
	zw := zlib.NewWriter(&sparseBuf)
	_, _ = zw.Write(rawSparse)
	_ = zw.Close()
	sparseTexels := sparseBuf.Bytes()
	layers := make([]LayerInput, 0, 70)
	for i := 0; i < 70; i++ {
		layers = append(layers, LayerInput{
			BlockX:      int32(i),
			BlockY:      64,
			BlockZ:      0,
			SurfaceID:   0,
			Face:        2,
			QuadVerts:   MakeUnitFaceQuadVerts(2),
			TexelFormat: TexelFormatRGBA8BinaryAlpha,
			Width:       64,
			Height:      64,
			BlockHash:   1,
			Texels:      sparseTexels,
		})
	}
	_, err = st.CreateDrawing(ctx, CreateDrawingParams{
		AuthorUUID:           "11111111-1111-1111-1111-111111111111",
		AuthorName:           "BombTester",
		ServerID:             wctx.ServerID,
		BackendID:            wctx.BackendID,
		DimensionID:          wctx.DimensionID,
		MaxLayersPerDrawing:  128,
		MaxTexelsPerDrawing:  10000,
		MaxDrawingsPerPlayer: 10,
		MaxTexelsPerPlayer:   100000,
		MaxLayersPerFace:     8,
		MaxLayersPerBlock:    24,
		MinResolution:        1,
		MaxResolution:        64,
		Layers:               layers,
	})
	if !errors.Is(err, ErrInvalidLayerData) || !strings.Contains(err.Error(), "decoded canvas area") {
		t.Fatalf("expected ErrInvalidLayerData mentioning decoded canvas area, got %v", err)
	}
}

func TestAdminDeleteQuotaAntiBypassAndStorageHardening(t *testing.T) {
	ctx := context.Background()
	st, err := Open(ctx, filepath.Join(t.TempDir(), "hardening.db"))
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	defer func() { _ = st.Close() }()

	wctx, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName: "srv", DimensionID: "minecraft:overworld", BiomeZoomSeed: 7,
		MatchThreshold: 10, MismatchThreshold: 100, TrustedWriter: true,
	})
	if err != nil {
		t.Fatalf("ResolveWorldContext: %v", err)
	}

	// Build 4x4 texel payload where transparent pixel (a=0) carries non-zero RGB steganography.
	raw := make([]byte, 4*4*4)
	raw[0], raw[1], raw[2], raw[3] = 127, 178, 56, 255
	raw[4], raw[5], raw[6], raw[7] = 123, 200, 99, 0
	var zbuf bytes.Buffer
	zw := zlib.NewWriter(&zbuf)
	_, _ = zw.Write(raw)
	_ = zw.Close()

	alex := "11111111-1111-1111-1111-111111111111"
	admin := "99999999-9999-9999-9999-999999999999"
	res, err := st.CreateDrawing(ctx, CreateDrawingParams{
		AuthorUUID: alex, AuthorName: "Alex",
		ServerID: wctx.ServerID, BackendID: wctx.BackendID, DimensionID: wctx.DimensionID,
		MaxLayersPerDrawing: 10, MaxTexelsPerDrawing: 1000, MaxDrawingsPerPlayer: 5,
		MaxTexelsPerPlayer: 10000, MaxBytesPerPlayer: 4096,
		MaxLayersPerFace: 8, MaxLayersPerBlock: 24, MinResolution: 1, MaxResolution: 64,
		Layers: []LayerInput{{
			BlockX: 1, BlockY: 64, BlockZ: 1, SurfaceID: 0, Face: 2,
			QuadVerts: MakeUnitFaceQuadVerts(2), TexelFormat: TexelFormatRGBA8BinaryAlpha,
			Width: 4, Height: 4, BlockHash: 1, Texels: zbuf.Bytes(),
		}},
	})
	if err != nil {
		t.Fatalf("CreateDrawing: %v", err)
	}
	zr, err := zlib.NewReader(bytes.NewReader(res.StoredLayers[0].Texels))
	if err != nil {
		t.Fatalf("zlib.NewReader: %v", err)
	}
	decomp, err := io.ReadAll(zr)
	_ = zr.Close()
	if err != nil || len(decomp) < 8 || decomp[4] != 0 || decomp[5] != 0 || decomp[6] != 0 {
		t.Fatalf("expected transparent pixel RGB bytes zeroed, got (%v) %v", err, decomp[:8])
	}

	// Admin deletion MUST NOT free the griefer's retained quota.
	if _, err := st.DeleteDrawingWithRetention(ctx, res.DrawingID, admin, true,
		wctx.ServerID, wctx.BackendID, wctx.DimensionID, 5, 16*1024, 0); err != nil {
		t.Fatalf("admin DeleteDrawingWithRetention: %v", err)
	}
	blob := makeCompressedRGBA(4, 255, false)
	if _, err := st.CreateDrawing(ctx, CreateDrawingParams{
		AuthorUUID: alex, AuthorName: "Alex",
		ServerID: wctx.ServerID, BackendID: wctx.BackendID, DimensionID: wctx.DimensionID,
		MaxLayersPerDrawing: 10, MaxTexelsPerDrawing: 1000, MaxDrawingsPerPlayer: 5,
		MaxTexelsPerPlayer: 10000, MaxBytesPerPlayer: res.StoredBytes,
		MaxLayersPerFace: 8, MaxLayersPerBlock: 24, MinResolution: 1, MaxResolution: 64,
		Layers: []LayerInput{{
			BlockX: 2, BlockY: 64, BlockZ: 2, SurfaceID: 0, Face: 2,
			QuadVerts: MakeUnitFaceQuadVerts(2), TexelFormat: TexelFormatRGBA8BinaryAlpha,
			Width: 4, Height: 4, BlockHash: 1, Texels: blob,
		}},
	}); !errors.Is(err, ErrLimitBytes) {
		t.Fatalf("expected ErrLimitBytes while admin-deleted drawing stays in quota, got %v", err)
	}

	// Out-of-bounds world coordinates must be rejected.
	if _, err := st.CreateDrawing(ctx, CreateDrawingParams{
		AuthorUUID: admin, AuthorName: "Admin",
		ServerID: wctx.ServerID, BackendID: wctx.BackendID, DimensionID: wctx.DimensionID,
		MaxLayersPerDrawing: 10, MaxTexelsPerDrawing: 1000, MaxDrawingsPerPlayer: 5,
		MaxTexelsPerPlayer: 10000, MaxBytesPerPlayer: 4096,
		MaxLayersPerFace: 8, MaxLayersPerBlock: 24, MinResolution: 1, MaxResolution: 64,
		Layers: []LayerInput{{
			BlockX: 1, BlockY: 5000, BlockZ: 1, SurfaceID: 0, Face: 2,
			QuadVerts: MakeUnitFaceQuadVerts(2), TexelFormat: TexelFormatRGBA8BinaryAlpha,
			Width: 4, Height: 4, BlockHash: 1, Texels: blob,
		}},
	}); !errors.Is(err, ErrInvalidLayerData) {
		t.Fatalf("expected ErrInvalidLayerData for out-of-bounds BlockY, got %v", err)
	}

	// Untrusted backend cap rejects creating new seed backend beyond MaxBackendsPerServer=1.
	if _, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName: "srv", DimensionID: "minecraft:overworld", BiomeZoomSeed: 99,
		MaxBackendsPerServer: 1, TrustedWriter: false,
	}); !errors.Is(err, ErrLimitBackends) {
		t.Fatalf("expected ErrLimitBackends for untrusted caller exceeding MaxBackendsPerServer, got %v", err)
	}
}

func TestExternalBoundDriftRefreshCounterpartAndMerge(t *testing.T) {
	ctx := context.Background()
	st, err := Open(ctx, filepath.Join(t.TempDir(), "ext_drift.db"))
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	defer func() { _ = st.Close() }()

	// Seed 150 spawn chunks on backend-1 via xaero:-696316760.
	origFPs := make([]ChunkFingerprint, 0, 150)
	for i := int32(0); i < 150; i++ {
		origFPs = append(origFPs, ChunkFingerprint{ChunkX: i, ChunkZ: 0, Hash: int64(1000 + i)})
	}
	b1, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName: "pepeland", DimensionID: "minecraft:overworld", BiomeZoomSeed: 4141009,
		ExternalWorldID: "xaero:-696316760", ViaLogin: true, Fingerprints: origFPs,
		MatchThreshold: 10, MismatchThreshold: 100, TrustedWriter: true,
	})
	if err != nil {
		t.Fatalf("b1 resolve: %v", err)
	}

	// Simulate counterpart worldinfo:-696316760 connecting BEFORE chunks are scanned (0 FPs) — must alias to b1!
	aliasCtx, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName: "pepeland", DimensionID: "minecraft:overworld", BiomeZoomSeed: 4141009,
		ExternalWorldID: "worldinfo:-696316760", ViaLogin: true, Fingerprints: nil,
		MatchThreshold: 10, MismatchThreshold: 100, TrustedWriter: false,
	})
	if err != nil {
		t.Fatalf("alias resolve: %v", err)
	}
	if aliasCtx.BackendID != b1.BackendID || aliasCtx.ResolutionMethod != "external_id_counterpart_alias" {
		t.Fatalf("expected counterpart alias to backend %d, got %+v", b1.BackendID, aliasCtx)
	}

	// Also create a separate backend-2 on the same seed (e.g. a legacy split) containing some stale overlapping chunks
	// plus its own distinct region, so AllowRebind=true would see a decoy candidate, whereas AllowRebind=false keeps b1.
	decoyFPs := make([]ChunkFingerprint, 0, 25)
	for i := int32(500); i < 525; i++ {
		decoyFPs = append(decoyFPs, ChunkFingerprint{ChunkX: i, ChunkZ: 500, Hash: int64(800000 + i)})
	}
	decoy, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName: "pepeland", DimensionID: "minecraft:overworld", BiomeZoomSeed: 4141009,
		ExternalWorldID: "xaero:9999999", ViaLogin: true, Fingerprints: decoyFPs,
		MatchThreshold: 10, MismatchThreshold: 100, TrustedWriter: true,
	})
	if err != nil {
		t.Fatalf("decoy resolve: %v", err)
	}
	if decoy.BackendID == b1.BackendID {
		t.Fatalf("expected distinct decoy backend, got same %d", decoy.BackendID)
	}
	if _, _, _, err := st.RecordFingerprintsWithOptions(
		ctx, decoy.ServerID, decoy.BackendID, decoy.DimensionID, 4141009, origFPs[:25],
		0, 0, 10, 100, "admin-uuid", true, 2,
		RecordFingerprintsOptions{AllowRebind: false, RefreshCanonical: false},
	); err != nil {
		t.Fatalf("seed decoy overlap: %v", err)
	}

	rebuiltFPs := make([]ChunkFingerprint, 0, 150)
	for i := int32(0); i < 150; i++ {
		h := int64(1000 + i)
		if i >= 25 {
			h = int64(900000 + i)
		}
		rebuiltFPs = append(rebuiltFPs, ChunkFingerprint{ChunkX: i, ChunkZ: 0, Hash: h})
	}
	res, _, _, err := st.RecordFingerprintsWithOptions(
		ctx, b1.ServerID, b1.BackendID, b1.DimensionID, 4141009, rebuiltFPs,
		0, 0, 10, 100, "admin-uuid", true, 2,
		RecordFingerprintsOptions{AllowRebind: false, RefreshCanonical: true},
	)
	if err != nil {
		t.Fatalf("RecordFingerprintsWithOptions: %v", err)
	}
	if res.Rebound || res.BackendID != b1.BackendID {
		t.Fatalf("externalBound world must not rebind to %+v", res)
	}
	var updatedHash int64
	if err := st.db.QueryRowContext(ctx,
		`SELECT fingerprint FROM backend_fingerprints WHERE backend_id = ? AND chunk_x = 149 AND chunk_z = 0`,
		b1.BackendID,
	).Scan(&updatedHash); err != nil || updatedHash != 900149 {
		t.Fatalf("expected refreshed canonical hash 900149, got %d (err=%v)", updatedHash, err)
	}

	// Merging decoy (with artificially newer updated_at on chunk 0) into b1 must keep the newer timestamp hash.
	if _, err := st.db.ExecContext(ctx,
		`UPDATE backend_fingerprints SET fingerprint = 777777, updated_at = updated_at + 60000 WHERE backend_id = ? AND chunk_x = 0 AND chunk_z = 0`,
		decoy.BackendID,
	); err != nil {
		t.Fatalf("bump decoy timestamp: %v", err)
	}
	if _, err := st.MergeBackends(ctx, decoy.BackendID, b1.BackendID); err != nil {
		t.Fatalf("MergeBackends: %v", err)
	}
	var mergedHash int64
	if err := st.db.QueryRowContext(ctx,
		`SELECT fingerprint FROM backend_fingerprints WHERE backend_id = ? AND chunk_x = 0 AND chunk_z = 0`,
		b1.BackendID,
	).Scan(&mergedHash); err != nil || mergedHash != 777777 {
		t.Fatalf("expected MergeBackends to prefer newer fingerprint 777777, got %d (err=%v)", mergedHash, err)
	}
}
