package console

import (
	"context"
	"errors"
	"fmt"
	"strconv"
	"strings"
	"time"

	"graffiti-server/internal/e2e"
	"graffiti-server/internal/relay"
)

func (e *Executor) execNode(ctx context.Context, args []string) (string, error) {
	if e.relayStore == nil {
		return "", errors.New("node management commands are only available in --mode=relay")
	}
	if len(args) == 0 {
		return "", errors.New("usage: node <pending|list|info|approve|reject|revoke|ban|unban|set-limit> ...")
	}

	switch strings.ToLower(args[0]) {
	case "pending":
		list, err := e.relayStore.ListPending(ctx)
		if err != nil {
			return "", err
		}
		if len(list) == 0 {
			return "Pending node queue is empty.", nil
		}
		var b strings.Builder
		fmt.Fprintf(&b, "Pending node requests (%d):\n", len(list))
		for _, rec := range list {
			submittedAt := time.UnixMilli(rec.DraftSubmittedMs).Format("2006-01-02 15:04:05")
			shortHash := rec.Draft.ShortHash()
			if rec.HasPendingUpdate && rec.Status == relay.StatusApproved {
				fmt.Fprintf(&b, "  - [UPDATE] %s (code=%s, hash=%s, submitted=%s, ip=%s)\n", rec.NodeID, rec.Code, shortHash, submittedAt, rec.DraftIP)
				fmt.Fprintf(&b, "      name:     %q -> %q\n", rec.Approved.NodeName, rec.Draft.NodeName)
				fmt.Fprintf(&b, "      contact:  %q -> %q\n", rec.Approved.Contact, rec.Draft.Contact)
				fmt.Fprintf(&b, "      purpose:  %q -> %q\n", rec.Approved.Purpose, rec.Draft.Purpose)
				fmt.Fprintf(&b, "      audience: %q -> %q\n", rec.Approved.Audience, rec.Draft.Audience)
			} else {
				fmt.Fprintf(&b, "  - [NEW] %s (hash=%s, submitted=%s, ip=%s)\n", rec.NodeID, shortHash, submittedAt, rec.DraftIP)
				fmt.Fprintf(&b, "      name:     %q\n", rec.Draft.NodeName)
				fmt.Fprintf(&b, "      contact:  %q\n", rec.Draft.Contact)
				fmt.Fprintf(&b, "      purpose:  %q\n", rec.Draft.Purpose)
				fmt.Fprintf(&b, "      audience: %q\n", rec.Draft.Audience)
			}
			fmt.Fprintf(&b, "      approve:  node approve %s %s\n", rec.NodeID, shortHash)
		}
		return strings.TrimRight(b.String(), "\n"), nil

	case "list":
		filter := ""
		if len(args) >= 2 {
			filter = args[1]
		}
		list, err := e.relayStore.ListNodes(ctx, filter)
		if err != nil {
			return "", err
		}
		if len(list) == 0 {
			return "No nodes matched filter.", nil
		}
		var online map[string]relay.OnlineTunnelStats
		if e.relaySrv != nil {
			online = e.relaySrv.OnlineStats()
		}
		var b strings.Builder
		fmt.Fprintf(&b, "Nodes (%d):\n", len(list))
		for _, rec := range list {
			displayName := rec.Approved.NodeName
			if displayName == "" {
				displayName = rec.Draft.NodeName
			}
			contact := rec.Approved.Contact
			if contact == "" {
				contact = rec.Draft.Contact
			}
			codeCol := rec.Code
			if codeCol == "" {
				codeCol = "-"
			}
			liveTag := "offline"
			if st, ok := online[rec.NodeID]; ok {
				liveTag = fmt.Sprintf("ONLINE %d/%d", st.ActiveClients, st.MaxClients)
			}
			updTag := ""
			if rec.HasPendingUpdate {
				updTag = " [UPDATE PENDING]"
			}
			fmt.Fprintf(&b, "  - %-24s status=%-8s code=%-6s %-13s max=%d name=%q contact=%q%s\n",
				rec.NodeID, rec.Status, codeCol, "["+liveTag+"]", rec.MaxClients, displayName, contact, updTag)
		}
		return strings.TrimRight(b.String(), "\n"), nil

	case "info":
		if len(args) != 2 {
			return "", errors.New("usage: node info <node_id|code>")
		}
		rec, err := e.relayStore.ResolveSelector(ctx, args[1])
		if err != nil {
			return "", err
		}
		audit, _ := e.relayStore.ListAudit(ctx, rec.NodeID, 15)
		var b strings.Builder
		fmt.Fprintf(&b, "Node ID: %s\n", rec.NodeID)
		if fp, err := e2e.KeyFingerprint(rec.PublicKey); err == nil {
			fmt.Fprintf(&b, "Key Fingerprint: %s\n", fp)
		}
		if rec.Code != "" {
			if invite, err := e2e.FormatInviteCode(rec.Code, rec.PublicKey); err == nil {
				fmt.Fprintf(&b, "Invite Code: %s\n", invite)
			}
		}
		fmt.Fprintf(&b, "Status: %s | Code: %s | MaxClients: %d | PendingUpdate: %v\n",
			rec.Status, nonEmptyOrDash(rec.Code), rec.MaxClients, rec.HasPendingUpdate)
		if rec.DraftHash != "" && (rec.HasPendingUpdate || rec.Status != relay.StatusApproved) {
			fmt.Fprintf(&b, "Draft Hash: %s\n", rec.Draft.ShortHash())
		}
		if rec.Approved.NodeName != "" {
			fmt.Fprintf(&b, "Approved: name=%q contact=%q\n  purpose=%q\n  audience=%q\n",
				rec.Approved.NodeName, rec.Approved.Contact, rec.Approved.Purpose, rec.Approved.Audience)
		}
		if !rec.Draft.IsEmpty() && (rec.HasPendingUpdate || rec.Status != relay.StatusApproved) {
			fmt.Fprintf(&b, "Draft: name=%q contact=%q ip=%s\n  purpose=%q\n  audience=%q\n",
				rec.Draft.NodeName, rec.Draft.Contact, rec.DraftIP, rec.Draft.Purpose, rec.Draft.Audience)
		}
		if rec.RejectReason != "" {
			fmt.Fprintf(&b, "Last Reject Reason: %s\n", rec.RejectReason)
		}
		if rec.BanReason != "" {
			fmt.Fprintf(&b, "Ban Reason: %s\n", rec.BanReason)
		}
		if len(audit) > 0 {
			b.WriteString("Recent Audit:\n")
			for _, a := range audit {
				fmt.Fprintf(&b, "  - [%s] %s by %s: %s\n",
					time.UnixMilli(a.CreatedAtMs).Format("2006-01-02 15:04:05"), a.Action, a.Actor, a.DetailsJSON)
			}
		}
		return strings.TrimRight(b.String(), "\n"), nil

	case "approve":
		if len(args) < 2 || len(args) > 3 {
			return "", errors.New("usage: node approve <node_id|code> [draft_hash]")
		}
		expectedHash := ""
		if len(args) == 3 {
			expectedHash = args[2]
		}
		res, err := e.relayStore.Approve(ctx, args[1], expectedHash)
		if err != nil {
			return "", err
		}
		if e.relaySrv != nil {
			e.relaySrv.PushMetaUpdate(res.Record)
		}
		invite, _ := e2e.FormatInviteCode(res.Record.Code, res.Record.PublicKey)
		if res.WasUpdate {
			return fmt.Sprintf("Approved update for node %s (code=%s, invite=%s, name=%q).",
				res.Record.NodeID, res.Record.Code, invite, res.Record.Approved.NodeName), nil
		}
		return fmt.Sprintf("Approved node %s! Invite code: %s | Room code: %s (name=%q, max_clients=%d).",
			res.Record.NodeID, invite, res.Record.Code, res.Record.Approved.NodeName, res.Record.MaxClients), nil

	case "reject":
		if len(args) < 2 {
			return "", errors.New("usage: node reject <node_id|code> [reason...]")
		}
		reason := strings.Join(args[2:], " ")
		rec, wasUpd, err := e.relayStore.Reject(ctx, args[1], reason)
		if err != nil {
			return "", err
		}
		if wasUpd {
			return fmt.Sprintf("Rejected pending update for %s (code=%s stays online with old approved data).", rec.NodeID, rec.Code), nil
		}
		return fmt.Sprintf("Rejected node %s (reason: %s).", rec.NodeID, rec.RejectReason), nil

	case "revoke":
		if len(args) < 2 {
			return "", errors.New("usage: node revoke <node_id|code> [reason...]")
		}
		reason := strings.Join(args[2:], " ")
		rec, err := e.relayStore.Revoke(ctx, args[1], reason)
		if err != nil {
			return "", err
		}
		kicked := false
		if e.relaySrv != nil {
			kicked = e.relaySrv.KickNode(rec.NodeID, rec.RejectReason)
		}
		return fmt.Sprintf("Revoked node %s (tunnel disconnected=%v).", rec.NodeID, kicked), nil

	case "ban":
		if len(args) < 2 {
			return "", errors.New("usage: node ban <node_id|code> [reason...]")
		}
		reason := strings.Join(args[2:], " ")
		rec, err := e.relayStore.Ban(ctx, args[1], reason)
		if err != nil {
			return "", err
		}
		kicked := false
		if e.relaySrv != nil {
			kicked = e.relaySrv.KickNode(rec.NodeID, rec.BanReason)
		}
		return fmt.Sprintf("Banned node %s (tunnel disconnected=%v, reason=%q).", rec.NodeID, kicked, rec.BanReason), nil

	case "unban":
		if len(args) != 2 {
			return "", errors.New("usage: node unban <node_id>")
		}
		rec, err := e.relayStore.Unban(ctx, args[1])
		if err != nil {
			return "", err
		}
		return fmt.Sprintf("Unbanned node %s (status=%s).", rec.NodeID, rec.Status), nil

	case "set-limit":
		if len(args) != 3 {
			return "", errors.New("usage: node set-limit <node_id|code> <max_clients>")
		}
		limit, err := strconv.Atoi(args[2])
		if err != nil {
			return "", errors.New("max_clients must be a positive integer")
		}
		rec, err := e.relayStore.SetMaxClients(ctx, args[1], limit)
		if err != nil {
			return "", err
		}
		if e.relaySrv != nil {
			e.relaySrv.PushMetaUpdate(rec)
		}
		return fmt.Sprintf("Updated max_clients=%d for node %s (code=%s).", rec.MaxClients, rec.NodeID, nonEmptyOrDash(rec.Code)), nil

	default:
		return "", fmt.Errorf("unknown node subcommand %q", args[0])
	}
}

func (e *Executor) execRelayClient(ctx context.Context, args []string) (string, error) {
	if e.nodeClient == nil {
		return "", errors.New("relay commands are only available in --mode=node")
	}
	if len(args) == 0 || strings.EqualFold(args[0], "status") {
		return e.nodeClient.StatusSummary(), nil
	}
	switch strings.ToLower(args[0]) {
	case "resubmit", "update":
		return e.nodeClient.SubmitOrUpdate(ctx, true)
	default:
		return "", errors.New("usage: relay <status|resubmit>")
	}
}

func nonEmptyOrDash(s string) string {
	if strings.TrimSpace(s) == "" {
		return "-"
	}
	return s
}
