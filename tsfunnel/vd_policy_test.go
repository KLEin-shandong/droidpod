package main

import (
	"bytes"
	"context"
	"encoding/json"
	"math"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestParseVdIdleTimeoutMinutes(t *testing.T) {
	valid := []struct {
		name string
		args map[string]any
		want int
	}{
		{"nil args defaults to 30", nil, 30},
		{"omitted defaults to 30", map[string]any{}, 30},
		{"explicit nil defaults to 30", map[string]any{"idle_timeout_minutes": nil}, 30},
		{"zero disables timeout", map[string]any{"idle_timeout_minutes": 0}, 0},
		{"one minute", map[string]any{"idle_timeout_minutes": 1}, 1},
		{"float64 whole number", map[string]any{"idle_timeout_minutes": float64(45)}, 45},
		{"json.Number whole number", map[string]any{"idle_timeout_minutes": json.Number("120")}, 120},
		{"max 24 hours (1440)", map[string]any{"idle_timeout_minutes": 1440}, 1440},
	}
	for _, tc := range valid {
		t.Run(tc.name, func(t *testing.T) {
			got, err := parseVdIdleTimeoutMinutes(tc.args)
			if err != nil {
				t.Fatalf("unexpected error: %v", err)
			}
			if got != tc.want {
				t.Errorf("got %d, want %d", got, tc.want)
			}
		})
	}

	invalid := []struct {
		name string
		raw  any
	}{
		{"negative", -1},
		{"negative float", float64(-5)},
		{"over 24 hours", 1441},
		{"way over 24 hours", 10000},
		{"fractional float", 1.5},
		{"fractional json.Number", json.Number("12.5")},
		{"NaN", math.NaN()},
		{"Inf", math.Inf(1)},
		{"string", "30"},
		{"bool", true},
	}
	for _, tc := range invalid {
		t.Run("reject_"+tc.name, func(t *testing.T) {
			if got, err := parseVdIdleTimeoutMinutes(map[string]any{"idle_timeout_minutes": tc.raw}); err == nil {
				t.Errorf("expected error for %v, got %d", tc.raw, got)
			}
		})
	}
}

func TestValidateVdStartArgs(t *testing.T) {
	if err := validateVdStartArgs(nil); err != nil {
		t.Fatalf("nil args should pass: %v", err)
	}
	if err := validateVdStartArgs(map[string]any{
		"package":              "com.hihonor.calculator",
		"width":                float64(720),
		"height":               float64(1584),
		"dpi":                  float64(320),
		"idle_timeout_minutes": float64(60),
	}); err != nil {
		t.Fatalf("valid full args should pass: %v", err)
	}

	badCases := []struct {
		name string
		args map[string]any
	}{
		{"width too small", map[string]any{"width": 100}},
		{"width too large", map[string]any{"width": 1081}},
		{"width negative", map[string]any{"width": -720}},
		{"width fractional", map[string]any{"width": 720.5}},
		{"height too small", map[string]any{"height": 239}},
		{"height too large", map[string]any{"height": 2401}},
		{"dpi too small", map[string]any{"dpi": 100}},
		{"dpi too large", map[string]any{"dpi": 641}},
		{"idle timeout negative", map[string]any{"idle_timeout_minutes": -1}},
		{"idle timeout >24h", map[string]any{"idle_timeout_minutes": 1441}},
		{"non-string package", map[string]any{"package": 123}},
	}
	for _, tc := range badCases {
		t.Run(tc.name, func(t *testing.T) {
			if err := validateVdStartArgs(tc.args); err == nil {
				t.Errorf("expected validation error for %v", tc.args)
			}
		})
	}
}

func TestVdIdleTimeoutCalculations(t *testing.T) {
	base := time.Date(2026, 12, 14, 18, 0, 0, 0, time.UTC)

	// Disabled timeout (0 minutes) produces zero deadline and never expires.
	if d := vdIdleTimeoutDuration(0); d != 0 {
		t.Errorf("duration(0) = %v, want 0", d)
	}
	if d := vdIdleTimeoutDuration(-10); d != 0 {
		t.Errorf("duration(-10) = %v, want 0", d)
	}
	if dl := vdIdleDeadline(base, 0); !dl.IsZero() {
		t.Errorf("deadline(0) = %v, want zero", dl)
	}
	if vdIdleExpired(base.Add(48*time.Hour), time.Time{}, true) {
		t.Errorf("disabled timeout should never expire")
	}
	if rem := vdIdleRemainingSeconds(base, time.Time{}, true); rem != 0 {
		t.Errorf("remaining for disabled timeout = %d, want 0", rem)
	}

	// Default 30 minutes.
	dl30 := vdIdleDeadline(base, defaultVdIdleTimeoutMinutes)
	if !dl30.Equal(base.Add(30 * time.Minute)) {
		t.Fatalf("deadline(30) = %v, want +30m", dl30)
	}
	if rem := vdIdleRemainingSeconds(base, dl30, true); rem != 1800 {
		t.Errorf("remaining at t=0 = %d, want 1800", rem)
	}
	if rem := vdIdleRemainingSeconds(base.Add(29*time.Minute+59*time.Second+500*time.Millisecond), dl30, true); rem != 1 {
		t.Errorf("remaining 500ms before deadline = %d, want 1", rem)
	}
	if vdIdleExpired(base.Add(30*time.Minute-time.Millisecond), dl30, true) {
		t.Errorf("1ms before deadline should not be expired")
	}
	if !vdIdleExpired(base.Add(30*time.Minute), dl30, true) {
		t.Errorf("at exact deadline should be expired")
	}
	if rem := vdIdleRemainingSeconds(base.Add(30*time.Minute), dl30, true); rem != 0 {
		t.Errorf("remaining at deadline = %d, want 0", rem)
	}
	if vdIdleExpired(base.Add(45*time.Minute), dl30, false) {
		t.Errorf("inactive display should not report expired")
	}
	if rem := vdIdleRemainingSeconds(base, dl30, false); rem != 0 {
		t.Errorf("inactive display remaining = %d, want 0", rem)
	}

	// Upper bound clamping (>24h clamps to 24h).
	if d := vdIdleTimeoutDuration(2000); d != 24*time.Hour {
		t.Errorf("duration(2000) = %v, want 24h", d)
	}
}

func TestVirtualDisplayStartRejectsInvalidArgsBeforeBridge(t *testing.T) {
	var bridgeCalls int
	app := newBridgeApp(t, func(req bridgeRequest) any {
		bridgeCalls++
		return map[string]any{"outcome": "sent", "display_id": 3, "active": true}
	})

	for _, bad := range []map[string]any{
		{"idle_timeout_minutes": -1},
		{"idle_timeout_minutes": 1441},
		{"idle_timeout_minutes": 1.5},
		{"idle_timeout_minutes": "30"},
		{"width": 100},
		{"height": 3000},
		{"dpi": 999},
	} {
		text, isError := callTool(t, app, context.Background(), "phone_virtual_display_start", bad)
		m := decode(t, text)
		if !isError || m["error_code"] != "invalid_args" || m["outcome"] != "not_sent" {
			t.Errorf("bad args %v: got isError=%v %s, want not_sent / invalid_args", bad, isError, text)
		}
	}
	if bridgeCalls != 0 {
		t.Errorf("bridgeCalls = %d after invalid start args, want 0", bridgeCalls)
	}

	// Valid idle_timeout_minutes values (0, 15, 1440) reach the bridge untouched.
	for _, minutes := range []int{0, 15, 1440} {
		text, isError := callTool(t, app, context.Background(), "phone_virtual_display_start", map[string]any{
			"package":              "com.hihonor.calculator",
			"idle_timeout_minutes": minutes,
		})
		if isError {
			t.Errorf("idle_timeout_minutes=%d unexpectedly failed: %s", minutes, text)
		}
	}
	if bridgeCalls != 3 {
		t.Errorf("bridgeCalls = %d after 3 valid start calls, want 3", bridgeCalls)
	}
}

func TestVirtualDisplayToolsBlockedWhilePausedAndAfterRevoke(t *testing.T) {
	bridgeCalls := 0
	bridge := linkedBridge("secret", func(w http.ResponseWriter, r *http.Request) {
		bridgeCalls++
		_ = json.NewEncoder(w).Encode(map[string]any{
			"ok":     true,
			"result": map[string]any{"outcome": "sent", "active": false, "display_id": -1},
		})
	})
	defer bridge.Close()

	app := newApp(t.TempDir(), bridge.URL, "secret")
	app.pairingCode = func() (string, error) { return testCode, nil }
	srv := httptest.NewServer(app)
	defer srv.Close()
	ctl := newControlServer(t, app)

	clientID := registerClient(t, srv, testRedirect)
	access, _ := issueToken(t, srv, clientID)

	vdCalls := []struct {
		name string
		args map[string]any
	}{
		{"phone_virtual_display_start", map[string]any{"package": "com.hihonor.calculator"}},
		{"phone_virtual_display_status", map[string]any{}},
		{"phone_virtual_display_stop", map[string]any{}},
		{"phone_screenshot", map[string]any{"display_id": -1}},
		{"phone_get_tree", map[string]any{"display_id": -1}},
		{"phone_click", map[string]any{"x": 100, "y": 200, "display_id": -1}},
		{"phone_scroll", map[string]any{"direction": "down", "display_id": -1}},
		{"phone_global_action", map[string]any{"action": "back", "display_id": -1}},
	}

	callViaHTTP := func(token, toolName string, args map[string]any) (int, map[string]any) {
		t.Helper()
		payload, _ := json.Marshal(map[string]any{
			"jsonrpc": "2.0",
			"id":      1,
			"method":  "tools/call",
			"params":  map[string]any{"name": toolName, "arguments": args},
		})
		req, _ := http.NewRequest("POST", srv.URL+"/mcp", bytes.NewReader(payload))
		req.Header.Set("Content-Type", "application/json")
		if token != "" {
			req.Header.Set("Authorization", "Bearer "+token)
		}
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatalf("POST /mcp (%s): %v", toolName, err)
		}
		defer resp.Body.Close()
		var out map[string]any
		_ = json.NewDecoder(resp.Body).Decode(&out)
		return resp.StatusCode, out
	}

	// Pause: every virtual display tool must be rejected with 503 server_paused and 0 bridge calls.
	if status, out := control(t, ctl, "secret", "POST", "/control/pause", `{"paused":true}`); status != http.StatusOK || out["paused"] != true {
		t.Fatalf("pause failed: %d %v", status, out)
	}
	bridgeCalls = 0
	for _, tc := range vdCalls {
		status, body := callViaHTTP(access, tc.name, tc.args)
		if status != http.StatusServiceUnavailable || body["error"] != "server_paused" {
			t.Errorf("%s while paused: status %d body %v, want 503 server_paused", tc.name, status, body)
		}
	}
	if bridgeCalls != 0 {
		t.Errorf("bridgeCalls while paused = %d, want 0", bridgeCalls)
	}

	// Unpause: virtual display tool reaches bridge again.
	if status, out := control(t, ctl, "secret", "POST", "/control/pause", `{"paused":false}`); status != http.StatusOK || out["paused"] != false {
		t.Fatalf("unpause failed: %d %v", status, out)
	}
	if status, _ := callViaHTTP(access, "phone_virtual_display_status", map[string]any{}); status != http.StatusOK {
		t.Fatalf("status after unpause: HTTP %d, want 200", status)
	}
	if bridgeCalls != 1 {
		t.Fatalf("bridgeCalls after unpause = %d, want 1", bridgeCalls)
	}

	// Revoke all: every virtual display tool with the revoked token gets 401 and 0 bridge calls.
	if status, out := control(t, ctl, "secret", "POST", "/control/revoke_all", `{}`); status != http.StatusOK || out["ok"] != true {
		t.Fatalf("revoke_all failed: %d %v", status, out)
	}
	bridgeCalls = 0
	for _, tc := range vdCalls {
		status, _ := callViaHTTP(access, tc.name, tc.args)
		if status != http.StatusUnauthorized {
			t.Errorf("%s after revoke_all: status %d, want 401", tc.name, status)
		}
	}
	if bridgeCalls != 0 {
		t.Errorf("bridgeCalls after revoke_all = %d, want 0", bridgeCalls)
	}
}

func TestVirtualDisplayM5ErrorHints(t *testing.T) {
	for code, want := range map[string]string{
		"device_locked":               "unlock",
		"blocked_app":                 "Sensitive App Guard",
		"virtual_display_stop_failed": "phone_virtual_display_status",
	} {
		app := newBridgeApp(t, func(req bridgeRequest) any {
			return map[string]any{"outcome": "not_sent", "error_code": code, "error": "refused"}
		})
		text, isError := callTool(t, app, context.Background(), "phone_virtual_display_start", map[string]any{})
		m := decode(t, text)
		if !isError || m["error_code"] != code {
			t.Errorf("%s: got isError=%v %s", code, isError, text)
		}
		if hint, _ := m["hint"].(string); !strings.Contains(hint, want) {
			t.Errorf("%s: hint %q should mention %q", code, hint, want)
		}
	}
}

func TestAccessibilityKeepAliveStatusAndHint(t *testing.T) {
	app := newBridgeApp(t, func(req bridgeRequest) any {
		switch req.Action {
		case "status":
			return map[string]any{
				"accessibility_enabled":   false,
				"accessibility_connected": false,
				"wake_lock_held":          true,
				"is_locked":               true,
			}
		case "virtual_display_status":
			return map[string]any{
				"active":                  false,
				"shizuku_connected":       true,
				"accessibility_connected": false,
				"real_screen_locked":      true,
				"wake_lock_held":          true,
			}
		case "get_tree":
			return map[string]any{
				"error_code": "accessibility_disabled",
				"error":      "The DroidPod accessibility service is not enabled on the phone.",
			}
		default:
			return map[string]any{}
		}
	})

	// phone_status reports accessibility_connected=false and wake_lock_held=true.
	stText, isErr := callTool(t, app, context.Background(), "phone_status", map[string]any{})
	if isErr {
		t.Fatalf("phone_status failed: %s", stText)
	}
	st := decode(t, stText)
	if st["accessibility_connected"] != false || st["wake_lock_held"] != true {
		t.Fatalf("phone_status keep-alive fields = %v", st)
	}

	// phone_virtual_display_status reports accessibility_connected=false and real_screen_locked=true.
	vdText, isErr := callTool(t, app, context.Background(), "phone_virtual_display_status", map[string]any{})
	if isErr {
		t.Fatalf("phone_virtual_display_status failed: %s", vdText)
	}
	vd := decode(t, vdText)
	if vd["accessibility_connected"] != false || vd["real_screen_locked"] != true {
		t.Fatalf("vd status fields = %v", vd)
	}

	// Disconnected accessibility returns explicit error_code + Settings > Accessibility hint.
	treeText, isErr := callTool(t, app, context.Background(), "phone_get_tree", map[string]any{})
	if !isErr {
		t.Fatalf("expected error when accessibility disconnected, got %s", treeText)
	}
	treeErr := decode(t, treeText)
	if treeErr["error_code"] != "accessibility_disabled" {
		t.Fatalf("error_code = %v, want accessibility_disabled", treeErr["error_code"])
	}
	hint, _ := treeErr["hint"].(string)
	if !strings.Contains(hint, "Settings > Accessibility") {
		t.Fatalf("hint %q should direct user to Settings > Accessibility", hint)
	}
}

func TestControlStatusReportsMCPActivity(t *testing.T) {
	bridge := linkedBridge("secret", func(w http.ResponseWriter, r *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{
			"ok":     true,
			"result": map[string]any{"accessibility_connected": true},
		})
	})
	defer bridge.Close()

	app := newApp(t.TempDir(), bridge.URL, "secret")
	app.pairingCode = func() (string, error) { return testCode, nil }
	srv := httptest.NewServer(app)
	defer srv.Close()
	ctl := newControlServer(t, app)
	defer ctl.Close()

	clientID := registerClient(t, srv, testRedirect)
	access, _ := issueToken(t, srv, clientID)

	// Before any MCP call: 0 streams, 0 activity timestamp.
	status, cs := control(t, ctl, "secret", "GET", "/control/status", "")
	if status != http.StatusOK {
		t.Fatalf("control status = %d", status)
	}
	if cs["mcp_active_streams"] != float64(0) || cs["last_mcp_activity_ms"] != float64(0) {
		t.Fatalf("initial MCP telemetry = %v", cs)
	}

	// Authenticated POST /mcp records activity timestamp.
	req, _ := http.NewRequest("POST", srv.URL+"/mcp", strings.NewReader(`{"jsonrpc":"2.0","id":1,"method":"ping"}`))
	req.Header.Set("Authorization", "Bearer "+access)
	req.Header.Set("Content-Type", "application/json")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("POST /mcp: %v", err)
	}
	resp.Body.Close()

	_, cs = control(t, ctl, "secret", "GET", "/control/status", "")
	if last, _ := cs["last_mcp_activity_ms"].(float64); last <= 0 {
		t.Fatalf("last_mcp_activity_ms = %v, want > 0 after POST /mcp", cs["last_mcp_activity_ms"])
	}

	// Open GET /mcp stream increments mcp_active_streams while connected.
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	sreq, _ := http.NewRequestWithContext(ctx, "GET", srv.URL+"/mcp", nil)
	sreq.Header.Set("Authorization", "Bearer "+access)
	sresp, err := http.DefaultClient.Do(sreq)
	if err != nil {
		t.Fatalf("GET /mcp: %v", err)
	}
	buf := make([]byte, 32)
	_, _ = sresp.Body.Read(buf) // Wait until ": connected\n\n" is written.

	_, cs = control(t, ctl, "secret", "GET", "/control/status", "")
	if cs["mcp_active_streams"] != float64(1) {
		t.Fatalf("mcp_active_streams while stream open = %v, want 1", cs["mcp_active_streams"])
	}
	cancel()
	sresp.Body.Close()
}

func TestRealScreen13AndVirtualDisplay3ToolContract(t *testing.T) {
	real13 := []string{
		"phone_status", "phone_get_tree", "phone_screenshot", "phone_click",
		"phone_type", "phone_scroll", "phone_wait", "phone_global_action",
		"phone_list_apps", "phone_open_app", "phone_open_url",
		"phone_notifications", "phone_reply_notification",
	}
	vd3 := []string{
		"phone_virtual_display_start", "phone_virtual_display_stop", "phone_virtual_display_status",
	}
	if len(mcpTools) != len(real13)+len(vd3) {
		t.Fatalf("mcpTools count = %d, want %d", len(mcpTools), len(real13)+len(vd3))
	}
	byName := map[string]map[string]any{}
	for _, tool := range mcpTools {
		byName[tool["name"].(string)] = tool
	}
	for _, name := range append(real13, vd3...) {
		if _, ok := byName[name]; !ok {
			t.Errorf("missing expected tool %q", name)
		}
		if _, ok := toolActions[name]; !ok {
			t.Errorf("missing toolActions mapping for %q", name)
		}
	}
	// Verify display_id routing parameter exists on the 5 VD-routable tools and defaults to real screen when omitted/0.
	for _, name := range []string{"phone_get_tree", "phone_screenshot", "phone_click", "phone_scroll", "phone_global_action"} {
		schema := byName[name]["inputSchema"].(map[string]any)
		props := schema["properties"].(map[string]any)
		if _, ok := props["display_id"]; !ok {
			t.Errorf("tool %q missing display_id property", name)
		}
	}
	if isVirtualDisplayArgs(nil) || isVirtualDisplayArgs(map[string]any{}) || isVirtualDisplayArgs(map[string]any{"display_id": 0}) {
		t.Error("omitted or 0 display_id must target real screen")
	}
	if !isVirtualDisplayArgs(map[string]any{"display_id": -1}) || !isVirtualDisplayArgs(map[string]any{"display_id": 5}) {
		t.Error("-1 or positive display_id must target virtual display")
	}
}
