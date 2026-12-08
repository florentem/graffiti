package storage

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"strings"
	"time"
)

var (
	ErrBackendNotFound    = errors.New("backend not found")
	ErrBackendMergeSame   = errors.New("cannot merge a backend into itself")
	ErrBackendDiffServers = errors.New("backends belong to different logical servers")
	ErrLimitBackends      = errors.New("backend limit reached for this server")
)

// ChunkFingerprint хранит отпечаток одного чанка (алгоритм Bobby).
type ChunkFingerprint struct {
	ChunkX int32
	ChunkZ int32
	Hash   int64
}

// WorldContextRequest описывает входные данные клиента для определения бэкенда и измерения.
type WorldContextRequest struct {
	ServerName           string
	DimensionID          string
	DimensionTypeID      string
	BiomeZoomSeed        int64
	ExternalWorldID      string
	ViaLogin             bool
	PreviousBackendID    int64
	Fingerprints         []ChunkFingerprint
	MatchThreshold       int
	MismatchThreshold    int
	PlayerUUID           string
	TrustedWriter        bool
	MinConsensus         int
	MaxBackendsPerServer int
}

// WorldContextResult содержит определённый сервером контекст мира.
type WorldContextResult struct {
	ServerID         int64
	ServerName       string
	BackendID        int64
	BackendName      string
	DimensionID      string
	ResolutionMethod string
}

// BackendSummary описывает бэкенд для консольной команды backend list.
type BackendSummary struct {
	ID                int64
	ServerID          int64
	ServerName        string
	Name              string
	BiomeZoomSeed     int64
	DrawingsCount     int64
	FingerprintsCount int64
	CreatedAt         int64
}

// FingerprintCheckResult возвращает итог догруженных отпечатков чанков.
type FingerprintCheckResult struct {
	BackendID        int64
	BackendName      string
	Rebound          bool
	ResolutionMethod string
	AddedCount       int
}

type backendRow struct {
	id            int64
	name          string
	biomeZoomSeed int64
}

// ResolveWorldContext определяет (server_id, backend_id, dimension_id) с учётом externalWorldId,
// biomeZoomSeed и отпечатков чанков (вариант Б с отступлением от Bobby).
func (s *Store) ResolveWorldContext(ctx context.Context, req WorldContextRequest) (WorldContextResult, error) {
	if strings.TrimSpace(req.ServerName) == "" {
		return WorldContextResult{}, errors.New("empty server name")
	}
	if strings.TrimSpace(req.DimensionID) == "" {
		return WorldContextResult{}, errors.New("empty dimension_id")
	}

	validFPs := filterValidFingerprints(req.Fingerprints)
	now := time.Now().UnixMilli()

	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return WorldContextResult{}, err
	}
	defer func() { _ = tx.Rollback() }()

	serverID, err := ensureServerTx(ctx, tx, req.ServerName, now)
	if err != nil {
		return WorldContextResult{}, err
	}

	var backendID int64
	var backendName string
	var method string
	var skipWrite bool

	if req.ExternalWorldID != "" {
		backendID, backendName, method, skipWrite, err = resolveByExternalIDTx(
			ctx, tx, serverID, req, validFPs, now,
		)
		if err != nil {
			return WorldContextResult{}, err
		}
	} else {
		backendID, backendName, method, skipWrite, err = resolveBySeedAndFingerprintsTx(
			ctx, tx, serverID, req, validFPs, now,
		)
		if err != nil {
			return WorldContextResult{}, err
		}
	}

	if !skipWrite {
		refreshCanonical := req.TrustedWriter && strings.TrimSpace(req.ExternalWorldID) != ""
		if err := recordFingerprintsTx(ctx, tx, backendID, req.DimensionID, validFPs, req.PlayerUUID, req.TrustedWriter, req.MinConsensus, refreshCanonical, now); err != nil {
			return WorldContextResult{}, err
		}
	}

	if err := tx.Commit(); err != nil {
		return WorldContextResult{}, err
	}

	return WorldContextResult{
		ServerID:         serverID,
		ServerName:       req.ServerName,
		BackendID:        backendID,
		BackendName:      backendName,
		DimensionID:      req.DimensionID,
		ResolutionMethod: method,
	}, nil
}

// RecordFingerprintsOptions управляет допустимостью rebind/split и обновлением канонических отпечатков.
type RecordFingerprintsOptions struct {
	AllowRebind      bool
	RefreshCanonical bool
}

// RecordFingerprints сохраняет новые отпечатки чанков (с кворумом для обычных игроков) и при конфликте
// переключает клиента на другой существующий бэкенд, либо (для админа) создаёт новый бэкенд.
func (s *Store) RecordFingerprints(
	ctx context.Context,
	serverID int64,
	backendID int64,
	dimensionID string,
	biomeZoomSeed int64,
	fps []ChunkFingerprint,
	seenMatch int,
	seenMismatch int,
	matchThreshold int,
	mismatchThreshold int,
	playerUUID string,
	trusted bool,
	minConsensus int,
) (FingerprintCheckResult, int, int, error) {
	return s.RecordFingerprintsWithOptions(
		ctx, serverID, backendID, dimensionID, biomeZoomSeed, fps,
		seenMatch, seenMismatch, matchThreshold, mismatchThreshold,
		playerUUID, trusted, minConsensus,
		RecordFingerprintsOptions{AllowRebind: true, RefreshCanonical: false},
	)
}

// RecordFingerprintsWithOptions сохраняет отпечатки чанков с явным контролем rebind/split и обновления кэша.
func (s *Store) RecordFingerprintsWithOptions(
	ctx context.Context,
	serverID int64,
	backendID int64,
	dimensionID string,
	biomeZoomSeed int64,
	fps []ChunkFingerprint,
	seenMatch int,
	seenMismatch int,
	matchThreshold int,
	mismatchThreshold int,
	playerUUID string,
	trusted bool,
	minConsensus int,
	opts RecordFingerprintsOptions,
) (FingerprintCheckResult, int, int, error) {
	validFPs := filterValidFingerprints(fps)
	if len(validFPs) == 0 {
		return FingerprintCheckResult{BackendID: backendID}, seenMatch, seenMismatch, nil
	}

	now := time.Now().UnixMilli()
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return FingerprintCheckResult{}, seenMatch, seenMismatch, err
	}
	defer func() { _ = tx.Rollback() }()

	if opts.AllowRebind {
		m, mm, err := compareFingerprintsTx(ctx, tx, backendID, dimensionID, validFPs)
		if err != nil {
			return FingerprintCheckResult{}, seenMatch, seenMismatch, err
		}
		totalMatch := seenMatch + m
		totalMismatch := seenMismatch + mm

		// Проверяем, не разошлись ли чанки с текущим предварительно выбранным бэкендом.
		if totalMismatch-totalMatch*2 > mismatchThreshold {
			candidates, err := listBackendsBySeedTx(ctx, tx, serverID, biomeZoomSeed)
			if err != nil {
				return FingerprintCheckResult{}, seenMatch, seenMismatch, err
			}

			var chosen *backendRow
			chosenScore := -1 << 30
			for i := range candidates {
				cand := &candidates[i]
				if cand.id == backendID {
					continue
				}
				cm, cmm, err := compareFingerprintsTx(ctx, tx, cand.id, dimensionID, validFPs)
				if err != nil {
					return FingerprintCheckResult{}, seenMatch, seenMismatch, err
				}
				if cmm-cm*2 > mismatchThreshold {
					continue
				}
				score := cm - cmm*2
				if score > matchThreshold && score > chosenScore {
					chosen = cand
					chosenScore = score
				}
			}

			var newID int64
			var newName string
			var method string
			if chosen != nil {
				newID = chosen.id
				newName = chosen.name
				method = "fingerprint_rebind"
			} else {
				if !trusted {
					// Не даём одному не-админу дробить общий мир или портить отпечатки при конфликте.
					return FingerprintCheckResult{BackendID: backendID}, seenMatch, seenMismatch, nil
				}
				newID, newName, err = createBackendTx(ctx, tx, serverID, biomeZoomSeed, now)
				if err != nil {
					return FingerprintCheckResult{}, seenMatch, seenMismatch, err
				}
				method = "fingerprint_split"
			}
			if err := recordFingerprintsTx(ctx, tx, newID, dimensionID, validFPs, playerUUID, trusted, minConsensus, opts.RefreshCanonical, now); err != nil {
				return FingerprintCheckResult{}, seenMatch, seenMismatch, err
			}
			if err := tx.Commit(); err != nil {
				return FingerprintCheckResult{}, seenMatch, seenMismatch, err
			}
			return FingerprintCheckResult{
				BackendID:        newID,
				BackendName:      newName,
				Rebound:          true,
				ResolutionMethod: method,
				AddedCount:       len(validFPs),
			}, 0, 0, nil
		}

		if err := recordFingerprintsTx(ctx, tx, backendID, dimensionID, validFPs, playerUUID, trusted, minConsensus, opts.RefreshCanonical, now); err != nil {
			return FingerprintCheckResult{}, seenMatch, seenMismatch, err
		}
		if err := tx.Commit(); err != nil {
			return FingerprintCheckResult{}, seenMatch, seenMismatch, err
		}

		return FingerprintCheckResult{
			BackendID:  backendID,
			AddedCount: len(validFPs),
		}, totalMatch, totalMismatch, nil
	}

	// Авторитативная привязка по external_world_id: rebind/split отключены, разрешаем обновление устаревших чанков для доверенного писателя.
	if err := recordFingerprintsTx(ctx, tx, backendID, dimensionID, validFPs, playerUUID, trusted, minConsensus, opts.RefreshCanonical, now); err != nil {
		return FingerprintCheckResult{}, seenMatch, seenMismatch, err
	}
	if err := tx.Commit(); err != nil {
		return FingerprintCheckResult{}, seenMatch, seenMismatch, err
	}

	return FingerprintCheckResult{
		BackendID:  backendID,
		AddedCount: len(validFPs),
	}, seenMatch, seenMismatch, nil
}

// ListBackends возвращает список бэкендов (опционально с фильтром по логическому серверу).
func (s *Store) ListBackends(ctx context.Context, serverName string) ([]BackendSummary, error) {
	query := `
SELECT
	b.id, b.server_id, s.name, b.name, b.biome_zoom_seed, b.created_at,
	(SELECT COUNT(*) FROM drawings d WHERE d.backend_id = b.id AND d.deleted_at IS NULL) AS drawings_cnt,
	(SELECT COUNT(*) FROM backend_fingerprints fp WHERE fp.backend_id = b.id) AS fp_cnt
FROM backends b
INNER JOIN servers s ON s.id = b.server_id
`
	var args []any
	if strings.TrimSpace(serverName) != "" {
		query += ` WHERE s.name = ? `
		args = append(args, strings.TrimSpace(serverName))
	}
	query += ` ORDER BY s.name ASC, b.id ASC`

	rows, err := s.readDB().QueryContext(ctx, query, args...)
	if err != nil {
		return nil, err
	}
	defer func() { _ = rows.Close() }()

	var out []BackendSummary
	for rows.Next() {
		var item BackendSummary
		if err := rows.Scan(
			&item.ID, &item.ServerID, &item.ServerName, &item.Name,
			&item.BiomeZoomSeed, &item.CreatedAt, &item.DrawingsCount, &item.FingerprintsCount,
		); err != nil {
			return nil, err
		}
		out = append(out, item)
	}
	return out, rows.Err()
}

// RenameBackend задаёт человекочитаемое имя бэкенду.
func (s *Store) RenameBackend(ctx context.Context, id int64, newName string) error {
	clean := strings.TrimSpace(newName)
	if clean == "" {
		return errors.New("backend name cannot be empty")
	}
	res, err := s.db.ExecContext(ctx, `UPDATE backends SET name = ? WHERE id = ?`, clean, id)
	if err != nil {
		return err
	}
	affected, err := res.RowsAffected()
	if err != nil {
		return err
	}
	if affected == 0 {
		return ErrBackendNotFound
	}
	return nil
}

// MergeBackends объединяет sourceID в targetID в одной транзакции (перенося рисунки, привязки и отпечатки).
func (s *Store) MergeBackends(ctx context.Context, sourceID, targetID int64) (int64, error) {
	if sourceID == targetID {
		return 0, ErrBackendMergeSame
	}

	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return 0, err
	}
	defer func() { _ = tx.Rollback() }()

	var srcServerID, dstServerID int64
	if err := tx.QueryRowContext(ctx, `SELECT server_id FROM backends WHERE id = ?`, sourceID).Scan(&srcServerID); err != nil {
		if errors.Is(err, sql.ErrNoRows) {
			return 0, fmt.Errorf("%w: %d", ErrBackendNotFound, sourceID)
		}
		return 0, err
	}
	if err := tx.QueryRowContext(ctx, `SELECT server_id FROM backends WHERE id = ?`, targetID).Scan(&dstServerID); err != nil {
		if errors.Is(err, sql.ErrNoRows) {
			return 0, fmt.Errorf("%w: %d", ErrBackendNotFound, targetID)
		}
		return 0, err
	}
	if srcServerID != dstServerID {
		return 0, ErrBackendDiffServers
	}

	// Перенумеровываем seq рисунков source по измерениям, чтобы не нарушить уникальный индекс в target.
	dimRows, err := tx.QueryContext(ctx,
		`SELECT DISTINCT dimension_id FROM drawings WHERE backend_id = ?`, sourceID,
	)
	if err != nil {
		return 0, err
	}
	var dims []string
	for dimRows.Next() {
		var d string
		if err := dimRows.Scan(&d); err != nil {
			_ = dimRows.Close()
			return 0, err
		}
		dims = append(dims, d)
	}
	if err := dimRows.Err(); err != nil {
		_ = dimRows.Close()
		return 0, err
	}
	_ = dimRows.Close()

	var movedDrawings int64
	for _, dim := range dims {
		var maxSeq int64
		if err := tx.QueryRowContext(ctx,
			`SELECT COALESCE(MAX(seq), 0) FROM drawings WHERE server_id = ? AND backend_id = ? AND dimension_id = ?`,
			dstServerID, targetID, dim,
		).Scan(&maxSeq); err != nil {
			return 0, err
		}

		// Собираем ID в порядке seq, затем переносим в target с новым seq.
		dRows, err := tx.QueryContext(ctx,
			`SELECT id FROM drawings WHERE backend_id = ? AND dimension_id = ? ORDER BY seq ASC`,
			sourceID, dim,
		)
		if err != nil {
			return 0, err
		}
		var drawingIDs []int64
		for dRows.Next() {
			var did int64
			if err := dRows.Scan(&did); err != nil {
				_ = dRows.Close()
				return 0, err
			}
			drawingIDs = append(drawingIDs, did)
		}
		if err := dRows.Err(); err != nil {
			_ = dRows.Close()
			return 0, err
		}
		_ = dRows.Close()

		for _, did := range drawingIDs {
			maxSeq++
			if _, err := tx.ExecContext(ctx,
				`UPDATE drawings SET backend_id = ?, seq = ? WHERE id = ?`,
				targetID, maxSeq, did,
			); err != nil {
				return 0, err
			}
			movedDrawings++
		}
	}

	if _, err := tx.ExecContext(ctx,
		`UPDATE backend_external_bindings SET backend_id = ? WHERE backend_id = ?`,
		targetID, sourceID,
	); err != nil {
		return 0, err
	}

	if _, err := tx.ExecContext(ctx, `
		INSERT INTO backend_fingerprints(backend_id, dimension_id, chunk_x, chunk_z, fingerprint, updated_at)
		SELECT ?, dimension_id, chunk_x, chunk_z, fingerprint, updated_at
		FROM backend_fingerprints WHERE backend_id = ?
		ON CONFLICT(backend_id, dimension_id, chunk_x, chunk_z) DO UPDATE SET
			fingerprint = excluded.fingerprint,
			updated_at = excluded.updated_at
		WHERE excluded.updated_at > backend_fingerprints.updated_at
	`, targetID, sourceID); err != nil {
		return 0, err
	}
	if _, err := tx.ExecContext(ctx, `DELETE FROM backend_fingerprints WHERE backend_id = ?`, sourceID); err != nil {
		return 0, err
	}
	if _, err := tx.ExecContext(ctx, `DELETE FROM backend_fingerprint_votes WHERE backend_id = ?`, sourceID); err != nil {
		return 0, err
	}
	if _, err := tx.ExecContext(ctx, `DELETE FROM backend_non_matching WHERE backend_a = ? OR backend_b = ?`, sourceID, sourceID); err != nil {
		return 0, err
	}
	if _, err := tx.ExecContext(ctx, `DELETE FROM backends WHERE id = ?`, sourceID); err != nil {
		return 0, err
	}

	if err := tx.Commit(); err != nil {
		return 0, err
	}
	return movedDrawings, nil
}

// GetBackendName возвращает актуальное имя бэкенда.
func (s *Store) GetBackendName(ctx context.Context, backendID int64) (string, error) {
	var name string
	err := s.readDB().QueryRowContext(ctx, `SELECT name FROM backends WHERE id = ?`, backendID).Scan(&name)
	if errors.Is(err, sql.ErrNoRows) {
		return "", ErrBackendNotFound
	}
	return name, err
}

func resolveByExternalIDTx(
	ctx context.Context,
	tx *sql.Tx,
	serverID int64,
	req WorldContextRequest,
	validFPs []ChunkFingerprint,
	now int64,
) (int64, string, string, bool, error) {
	// 1. Точное совпадение (server_id, external_world_id, dimension_id).
	var backendID int64
	var backendName string
	err := tx.QueryRowContext(ctx, `
		SELECT b.id, b.name
		FROM backend_external_bindings eb
		INNER JOIN backends b ON b.id = eb.backend_id
		WHERE eb.server_id = ? AND eb.external_world_id = ? AND eb.dimension_id = ?
	`, serverID, req.ExternalWorldID, req.DimensionID).Scan(&backendID, &backendName)
	if err == nil {
		return backendID, backendName, "external_id_exact", false, nil
	}
	if !errors.Is(err, sql.ErrNoRows) {
		return 0, "", "", false, err
	}

	// 2. Тот же external_world_id уже привязан к другому измерению бэкенда (MapModCompanion preferDefaultWorld=true).
	var sharedBackendID int64
	err = tx.QueryRowContext(ctx, `
		SELECT backend_id
		FROM backend_external_bindings
		WHERE server_id = ? AND external_world_id = ?
		LIMIT 1
	`, serverID, req.ExternalWorldID).Scan(&sharedBackendID)
	if err == nil {
		occupied, err := isDimensionBoundToOtherExtIDTx(ctx, tx, serverID, sharedBackendID, req.DimensionID, req.ExternalWorldID)
		if err != nil {
			return 0, "", "", false, err
		}
		if !occupied {
			if err := upsertExtBindingTx(ctx, tx, serverID, req.ExternalWorldID, req.DimensionID, sharedBackendID, req.BiomeZoomSeed, now); err != nil {
				return 0, "", "", false, err
			}
			bName, err := getBackendNameTx(ctx, tx, sharedBackendID)
			if err != nil {
				return 0, "", "", false, err
			}
			return sharedBackendID, bName, "external_id_shared_backend", false, nil
		}
	} else if !errors.Is(err, sql.ErrNoRows) {
		return 0, "", "", false, err
	}

	// 2b. Эквивалентный префикс того же внешнего ID (xaero:<id> <-> worldinfo:<id>) при совпадении сида
	// и отсутствии конфликта отпечатков: объединяем до появления полных чанков, чтобы не плодить дубль.
	if altExtID, ok := counterpartExternalID(req.ExternalWorldID); ok {
		var altBackendID int64
		var altSeed int64
		var altName string
		err := tx.QueryRowContext(ctx, `
			SELECT eb.backend_id, b.biome_zoom_seed, b.name
			FROM backend_external_bindings eb
			INNER JOIN backends b ON b.id = eb.backend_id
			WHERE eb.server_id = ? AND eb.external_world_id = ? AND eb.dimension_id = ?
			LIMIT 1
		`, serverID, altExtID, req.DimensionID).Scan(&altBackendID, &altSeed, &altName)
		if err == nil && altSeed == req.BiomeZoomSeed {
			m, mm, err := compareFingerprintsTx(ctx, tx, altBackendID, req.DimensionID, validFPs)
			if err != nil {
				return 0, "", "", false, err
			}
			if mm-m*2 <= req.MismatchThreshold {
				if err := upsertExtBindingTx(ctx, tx, serverID, req.ExternalWorldID, req.DimensionID, altBackendID, req.BiomeZoomSeed, now); err != nil {
					return 0, "", "", false, err
				}
				return altBackendID, altName, "external_id_counterpart_alias", false, nil
			}
		} else if err != nil && !errors.Is(err, sql.ErrNoRows) {
			return 0, "", "", false, err
		}
	}

	// 3. Внешний ID новый (например preferDefaultWorld=false на Paper или Multiverse):
	// проверяем переход по Respawn в рамках одного бэкенда или однозначное совпадение по сиду при свободном слоте измерения.
	if !req.ViaLogin && req.PreviousBackendID != 0 {
		var prevServerID, prevSeed int64
		var prevName string
		err := tx.QueryRowContext(ctx,
			`SELECT server_id, biome_zoom_seed, name FROM backends WHERE id = ?`,
			req.PreviousBackendID,
		).Scan(&prevServerID, &prevSeed, &prevName)
		if err == nil && prevServerID == serverID && prevSeed == req.BiomeZoomSeed {
			occupied, err := isDimensionBoundToOtherExtIDTx(ctx, tx, serverID, req.PreviousBackendID, req.DimensionID, req.ExternalWorldID)
			if err != nil {
				return 0, "", "", false, err
			}
			if !occupied {
				m, mm, err := compareFingerprintsTx(ctx, tx, req.PreviousBackendID, req.DimensionID, validFPs)
				if err != nil {
					return 0, "", "", false, err
				}
				if mm-m*2 <= req.MismatchThreshold {
					if err := upsertExtBindingTx(ctx, tx, serverID, req.ExternalWorldID, req.DimensionID, req.PreviousBackendID, req.BiomeZoomSeed, now); err != nil {
						return 0, "", "", false, err
					}
					return req.PreviousBackendID, prevName, "external_id_dimension_attach", false, nil
				}
			}
		} else if err != nil && !errors.Is(err, sql.ErrNoRows) {
			return 0, "", "", false, err
		}
	}

	candidates, err := listBackendsBySeedTx(ctx, tx, serverID, req.BiomeZoomSeed)
	if err != nil {
		return 0, "", "", false, err
	}

	// Если по отпечаткам чанков есть уверенное совпадение с существующим бэкендом того же seed,
	// привязываем новый externalWorldId как алиас (например worldinfo vs xaero на одном сервере).
	if len(validFPs) > 0 {
		var bestAlias *backendRow
		bestAliasScore := -1 << 30
		for i := range candidates {
			c := &candidates[i]
			m, mm, err := compareFingerprintsTx(ctx, tx, c.id, req.DimensionID, validFPs)
			if err != nil {
				return 0, "", "", false, err
			}
			if mm-m*2 > req.MismatchThreshold {
				continue
			}
			score := m - mm*2
			if score > req.MatchThreshold && score > bestAliasScore {
				bestAlias = c
				bestAliasScore = score
			}
		}
		if bestAlias != nil {
			if err := upsertExtBindingTx(ctx, tx, serverID, req.ExternalWorldID, req.DimensionID, bestAlias.id, req.BiomeZoomSeed, now); err != nil {
				return 0, "", "", false, err
			}
			return bestAlias.id, bestAlias.name, "external_id_seed_chunk_alias", false, nil
		}
	}

	var freeCandidates []backendRow
	for _, c := range candidates {
		occupied, err := isDimensionBoundToOtherExtIDTx(ctx, tx, serverID, c.id, req.DimensionID, req.ExternalWorldID)
		if err != nil {
			return 0, "", "", false, err
		}
		if occupied {
			continue
		}
		m, mm, err := compareFingerprintsTx(ctx, tx, c.id, req.DimensionID, validFPs)
		if err != nil {
			return 0, "", "", false, err
		}
		if mm-m*2 <= req.MismatchThreshold {
			freeCandidates = append(freeCandidates, c)
		}
	}
	if len(freeCandidates) == 1 {
		c := freeCandidates[0]
		if err := upsertExtBindingTx(ctx, tx, serverID, req.ExternalWorldID, req.DimensionID, c.id, req.BiomeZoomSeed, now); err != nil {
			return 0, "", "", false, err
		}
		return c.id, c.name, "external_id_unique_seed_attach", false, nil
	}

	maxBackends := normalizeMaxBackends(req.MaxBackendsPerServer)
	if !req.TrustedWriter {
		totalBackends, err := countServerBackendsTx(ctx, tx, serverID)
		if err != nil {
			return 0, "", "", false, err
		}
		if totalBackends >= maxBackends {
			if len(candidates) > 0 {
				fallback := candidates[0]
				if len(freeCandidates) > 0 {
					fallback = freeCandidates[0]
				}
				return fallback.id, fallback.name, "external_id_cap_fallback", true, nil
			}
			return 0, "", "", false, fmt.Errorf("%w (%d/%d)", ErrLimitBackends, totalBackends, maxBackends)
		}
	}

	newID, newName, err := createBackendTx(ctx, tx, serverID, req.BiomeZoomSeed, now)
	if err != nil {
		return 0, "", "", false, err
	}
	if err := upsertExtBindingTx(ctx, tx, serverID, req.ExternalWorldID, req.DimensionID, newID, req.BiomeZoomSeed, now); err != nil {
		return 0, "", "", false, err
	}
	return newID, newName, "external_id_new", false, nil
}

func resolveBySeedAndFingerprintsTx(
	ctx context.Context,
	tx *sql.Tx,
	serverID int64,
	req WorldContextRequest,
	validFPs []ChunkFingerprint,
	now int64,
) (int64, string, string, bool, error) {
	candidates, err := listBackendsBySeedTx(ctx, tx, serverID, req.BiomeZoomSeed)
	if err != nil {
		return 0, "", "", false, err
	}
	maxBackends := normalizeMaxBackends(req.MaxBackendsPerServer)
	if len(candidates) == 0 {
		if !req.TrustedWriter {
			if err := enforceBackendLimitTx(ctx, tx, serverID, maxBackends); err != nil {
				return 0, "", "", false, err
			}
		}
		newID, newName, err := createBackendTx(ctx, tx, serverID, req.BiomeZoomSeed, now)
		if err != nil {
			return 0, "", "", false, err
		}
		return newID, newName, "seed_new", false, nil
	}

	var bestStrong *backendRow
	bestStrongScore := -1 << 30
	var bestGreedy *backendRow
	bestGreedyScore := -1 << 30
	var leastBad *backendRow
	leastBadScore := -1 << 30

	for i := range candidates {
		c := &candidates[i]
		m, mm, err := compareFingerprintsTx(ctx, tx, c.id, req.DimensionID, validFPs)
		if err != nil {
			return 0, "", "", false, err
		}
		score := m - mm*2
		if score > leastBadScore || (score == leastBadScore && !req.ViaLogin && req.PreviousBackendID != 0 && c.id == req.PreviousBackendID) {
			leastBad = c
			leastBadScore = score
		}
		if mm-m*2 > req.MismatchThreshold {
			continue
		}
		if score > req.MatchThreshold && score > bestStrongScore {
			bestStrong = c
			bestStrongScore = score
		}
		if score > bestGreedyScore {
			bestGreedy = c
			bestGreedyScore = score
		} else if score == bestGreedyScore && !req.ViaLogin && req.PreviousBackendID != 0 && c.id == req.PreviousBackendID {
			bestGreedy = c
		}
	}

	if bestStrong != nil {
		return bestStrong.id, bestStrong.name, "fingerprint_match", false, nil
	}
	if bestGreedy != nil {
		return bestGreedy.id, bestGreedy.name, "seed_match", false, nil
	}

	if !req.TrustedWriter && leastBad != nil {
		// Не даём одному не-админу создавать новый бэкенд и загрязнять отпечатки при рассинхроне.
		return leastBad.id, leastBad.name, "seed_unverified_fallback", true, nil
	}
	if !req.TrustedWriter {
		if err := enforceBackendLimitTx(ctx, tx, serverID, maxBackends); err != nil {
			return 0, "", "", false, err
		}
	}

	newID, newName, err := createBackendTx(ctx, tx, serverID, req.BiomeZoomSeed, now)
	if err != nil {
		return 0, "", "", false, err
	}
	return newID, newName, "seed_split_conflict", false, nil
}

func ensureServerTx(ctx context.Context, tx *sql.Tx, serverName string, now int64) (int64, error) {
	if _, err := tx.ExecContext(ctx,
		`INSERT OR IGNORE INTO servers(name, created_at) VALUES (?, ?)`,
		serverName, now,
	); err != nil {
		return 0, err
	}
	var id int64
	if err := tx.QueryRowContext(ctx, `SELECT id FROM servers WHERE name = ?`, serverName).Scan(&id); err != nil {
		return 0, err
	}
	return id, nil
}

func createBackendTx(ctx context.Context, tx *sql.Tx, serverID, biomeZoomSeed, now int64) (int64, string, error) {
	res, err := tx.ExecContext(ctx,
		`INSERT INTO backends(server_id, name, biome_zoom_seed, created_at) VALUES (?, '', ?, ?)`,
		serverID, biomeZoomSeed, now,
	)
	if err != nil {
		return 0, "", err
	}
	id, err := res.LastInsertId()
	if err != nil {
		return 0, "", err
	}
	name := fmt.Sprintf("backend-%d", id)
	if _, err := tx.ExecContext(ctx, `UPDATE backends SET name = ? WHERE id = ?`, name, id); err != nil {
		return 0, "", err
	}
	return id, name, nil
}

func getBackendNameTx(ctx context.Context, tx *sql.Tx, backendID int64) (string, error) {
	var name string
	err := tx.QueryRowContext(ctx, `SELECT name FROM backends WHERE id = ?`, backendID).Scan(&name)
	return name, err
}

func listBackendsBySeedTx(ctx context.Context, tx *sql.Tx, serverID, biomeZoomSeed int64) ([]backendRow, error) {
	rows, err := tx.QueryContext(ctx,
		`SELECT id, name, biome_zoom_seed FROM backends WHERE server_id = ? AND biome_zoom_seed = ? ORDER BY id ASC`,
		serverID, biomeZoomSeed,
	)
	if err != nil {
		return nil, err
	}
	defer func() { _ = rows.Close() }()
	var out []backendRow
	for rows.Next() {
		var r backendRow
		if err := rows.Scan(&r.id, &r.name, &r.biomeZoomSeed); err != nil {
			return nil, err
		}
		out = append(out, r)
	}
	return out, rows.Err()
}

func isDimensionBoundToOtherExtIDTx(ctx context.Context, tx *sql.Tx, serverID, backendID int64, dimensionID, extID string) (bool, error) {
	var count int
	err := tx.QueryRowContext(ctx, `
		SELECT COUNT(*)
		FROM backend_external_bindings
		WHERE server_id = ? AND backend_id = ? AND dimension_id = ? AND external_world_id != ?
	`, serverID, backendID, dimensionID, extID).Scan(&count)
	return count > 0, err
}

func upsertExtBindingTx(ctx context.Context, tx *sql.Tx, serverID int64, extID, dimensionID string, backendID, biomeZoomSeed, now int64) error {
	_, err := tx.ExecContext(ctx, `
		INSERT INTO backend_external_bindings(server_id, external_world_id, dimension_id, backend_id, biome_zoom_seed, updated_at)
		VALUES (?, ?, ?, ?, ?, ?)
		ON CONFLICT(server_id, external_world_id, dimension_id) DO UPDATE SET
			backend_id = excluded.backend_id,
			biome_zoom_seed = excluded.biome_zoom_seed,
			updated_at = excluded.updated_at
	`, serverID, extID, dimensionID, backendID, biomeZoomSeed, now)
	return err
}

func compareFingerprintsTx(ctx context.Context, tx *sql.Tx, backendID int64, dimensionID string, fps []ChunkFingerprint) (matching int, mismatching int, err error) {
	if len(fps) == 0 {
		return 0, 0, nil
	}
	stmt, err := tx.PrepareContext(ctx, `
		SELECT fingerprint
		FROM backend_fingerprints
		WHERE backend_id = ? AND dimension_id = ? AND chunk_x = ? AND chunk_z = ?
	`)
	if err != nil {
		return 0, 0, err
	}
	defer func() { _ = stmt.Close() }()

	for _, fp := range fps {
		var stored int64
		scanErr := stmt.QueryRowContext(ctx, backendID, dimensionID, fp.ChunkX, fp.ChunkZ).Scan(&stored)
		if errors.Is(scanErr, sql.ErrNoRows) {
			continue
		}
		if scanErr != nil {
			return 0, 0, scanErr
		}
		if stored == fp.Hash {
			matching++
		} else {
			mismatching++
		}
	}
	return matching, mismatching, nil
}

func normalizeMaxBackends(limit int) int {
	if limit <= 0 {
		return 64
	}
	return limit
}

func enforceBackendLimitTx(ctx context.Context, tx *sql.Tx, serverID int64, maxBackends int) error {
	total, err := countServerBackendsTx(ctx, tx, serverID)
	if err != nil {
		return err
	}
	if total >= maxBackends {
		return fmt.Errorf("%w (%d/%d)", ErrLimitBackends, total, maxBackends)
	}
	return nil
}

func countServerBackendsTx(ctx context.Context, tx *sql.Tx, serverID int64) (int, error) {
	var cnt int
	err := tx.QueryRowContext(ctx, `SELECT COUNT(*) FROM backends WHERE server_id = ?`, serverID).Scan(&cnt)
	return cnt, err
}

func recordFingerprintsTx(
	ctx context.Context, tx *sql.Tx,
	backendID int64, dimensionID string, fps []ChunkFingerprint,
	playerUUID string, trusted bool, minConsensus int, refreshCanonical bool, now int64,
) error {
	if len(fps) == 0 {
		return nil
	}
	if trusted {
		return insertCanonicalFingerprintsTx(ctx, tx, backendID, dimensionID, fps, refreshCanonical, now)
	}
	playerKey := strings.TrimSpace(playerUUID)
	if playerKey == "" {
		return nil
	}
	if minConsensus <= 0 {
		minConsensus = 2
	}

	const maxVotesPerPlayerBackend = 4096
	var existingVotes int
	if err := tx.QueryRowContext(ctx, `
		SELECT COUNT(*) FROM backend_fingerprint_votes
		WHERE backend_id = ? AND player_uuid = ?
	`, backendID, playerKey).Scan(&existingVotes); err != nil {
		return err
	}

	checkCanonicalStmt, err := tx.PrepareContext(ctx, `
		SELECT 1 FROM backend_fingerprints
		WHERE backend_id = ? AND dimension_id = ? AND chunk_x = ? AND chunk_z = ?
		LIMIT 1
	`)
	if err != nil {
		return err
	}
	defer func() { _ = checkCanonicalStmt.Close() }()

	upsertVoteStmt, err := tx.PrepareContext(ctx, `
		INSERT INTO backend_fingerprint_votes(backend_id, dimension_id, chunk_x, chunk_z, fingerprint, player_uuid, updated_at)
		VALUES (?, ?, ?, ?, ?, ?, ?)
		ON CONFLICT(backend_id, dimension_id, chunk_x, chunk_z, player_uuid) DO UPDATE SET
			fingerprint = excluded.fingerprint,
			updated_at = excluded.updated_at
	`)
	if err != nil {
		return err
	}
	defer func() { _ = upsertVoteStmt.Close() }()

	checkExistingVoteStmt, err := tx.PrepareContext(ctx, `
		SELECT COUNT(*) FROM backend_fingerprint_votes
		WHERE backend_id = ? AND dimension_id = ? AND chunk_x = ? AND chunk_z = ? AND player_uuid = ?
	`)
	if err != nil {
		return err
	}
	defer func() { _ = checkExistingVoteStmt.Close() }()

	voteCountStmt, err := tx.PrepareContext(ctx, `
		SELECT fingerprint, COUNT(DISTINCT player_uuid) AS cnt
		FROM backend_fingerprint_votes
		WHERE backend_id = ? AND dimension_id = ? AND chunk_x = ? AND chunk_z = ?
		GROUP BY fingerprint
		ORDER BY cnt DESC, MAX(updated_at) DESC
		LIMIT 2
	`)
	if err != nil {
		return err
	}
	defer func() { _ = voteCountStmt.Close() }()

	promoteStmt, err := tx.PrepareContext(ctx, `
		INSERT OR IGNORE INTO backend_fingerprints(backend_id, dimension_id, chunk_x, chunk_z, fingerprint, updated_at)
		VALUES (?, ?, ?, ?, ?, ?)
	`)
	if err != nil {
		return err
	}
	defer func() { _ = promoteStmt.Close() }()

	pruneVotesStmt, err := tx.PrepareContext(ctx, `
		DELETE FROM backend_fingerprint_votes
		WHERE backend_id = ? AND dimension_id = ? AND chunk_x = ? AND chunk_z = ?
	`)
	if err != nil {
		return err
	}
	defer func() { _ = pruneVotesStmt.Close() }()

	for _, fp := range fps {
		var canonicalKnown int
		if cErr := checkCanonicalStmt.QueryRowContext(ctx, backendID, dimensionID, fp.ChunkX, fp.ChunkZ).Scan(&canonicalKnown); cErr == nil {
			continue
		} else if !errors.Is(cErr, sql.ErrNoRows) {
			return cErr
		}

		if existingVotes >= maxVotesPerPlayerBackend {
			var hasChunk int
			if err := checkExistingVoteStmt.QueryRowContext(ctx, backendID, dimensionID, fp.ChunkX, fp.ChunkZ, playerKey).Scan(&hasChunk); err != nil {
				return err
			}
			if hasChunk == 0 {
				continue
			}
		} else {
			var hasChunk int
			if err := checkExistingVoteStmt.QueryRowContext(ctx, backendID, dimensionID, fp.ChunkX, fp.ChunkZ, playerKey).Scan(&hasChunk); err != nil {
				return err
			}
			if hasChunk == 0 {
				existingVotes++
			}
		}

		if _, err := upsertVoteStmt.ExecContext(ctx, backendID, dimensionID, fp.ChunkX, fp.ChunkZ, fp.Hash, playerKey, now); err != nil {
			return err
		}

		rows, err := voteCountStmt.QueryContext(ctx, backendID, dimensionID, fp.ChunkX, fp.ChunkZ)
		if err != nil {
			return err
		}
		var topHash int64
		var topCnt, secondCnt int
		if rows.Next() {
			if err := rows.Scan(&topHash, &topCnt); err != nil {
				_ = rows.Close()
				return err
			}
			if rows.Next() {
				var dummy int64
				if err := rows.Scan(&dummy, &secondCnt); err != nil {
					_ = rows.Close()
					return err
				}
			}
		}
		if err := rows.Close(); err != nil {
			return err
		}
		if err := rows.Err(); err != nil {
			return err
		}
		if topCnt >= minConsensus && topCnt > secondCnt {
			if _, err := promoteStmt.ExecContext(ctx, backendID, dimensionID, fp.ChunkX, fp.ChunkZ, topHash, now); err != nil {
				return err
			}
			if _, err := pruneVotesStmt.ExecContext(ctx, backendID, dimensionID, fp.ChunkX, fp.ChunkZ); err != nil {
				return err
			}
		}
	}
	return nil
}

func counterpartExternalID(extID string) (string, bool) {
	if suffix, ok := strings.CutPrefix(extID, "xaero:"); ok && suffix != "" {
		return "worldinfo:" + suffix, true
	}
	if suffix, ok := strings.CutPrefix(extID, "worldinfo:"); ok && suffix != "" {
		return "xaero:" + suffix, true
	}
	return "", false
}

func insertCanonicalFingerprintsTx(ctx context.Context, tx *sql.Tx, backendID int64, dimensionID string, fps []ChunkFingerprint, refreshExisting bool, now int64) error {
	if len(fps) == 0 {
		return nil
	}
	query := `
		INSERT OR IGNORE INTO backend_fingerprints(backend_id, dimension_id, chunk_x, chunk_z, fingerprint, updated_at)
		VALUES (?, ?, ?, ?, ?, ?)
	`
	if refreshExisting {
		query = `
		INSERT INTO backend_fingerprints(backend_id, dimension_id, chunk_x, chunk_z, fingerprint, updated_at)
		VALUES (?, ?, ?, ?, ?, ?)
		ON CONFLICT(backend_id, dimension_id, chunk_x, chunk_z) DO UPDATE SET
			fingerprint = excluded.fingerprint,
			updated_at = excluded.updated_at
	`
	}
	stmt, err := tx.PrepareContext(ctx, query)
	if err != nil {
		return err
	}
	defer func() { _ = stmt.Close() }()

	for _, fp := range fps {
		if _, err := stmt.ExecContext(ctx, backendID, dimensionID, fp.ChunkX, fp.ChunkZ, fp.Hash, now); err != nil {
			return err
		}
	}
	return nil
}

func filterValidFingerprints(fps []ChunkFingerprint) []ChunkFingerprint {
	out := make([]ChunkFingerprint, 0, len(fps))
	seen := make(map[int64]struct{}, len(fps))
	for _, fp := range fps {
		// 0 (неизвестно) и 1 (low-entropy) зарезервированы по логике Bobby.
		if fp.Hash == 0 || fp.Hash == 1 {
			continue
		}
		key := (int64(fp.ChunkX) << 32) | int64(uint32(fp.ChunkZ))
		if _, dup := seen[key]; dup {
			continue
		}
		seen[key] = struct{}{}
		out = append(out, fp)
	}
	return out
}
