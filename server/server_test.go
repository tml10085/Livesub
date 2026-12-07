package main

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

const serverKey = "sk-server-test"

// fakeDashScope 模拟百炼：同传连接先发 session.created，之后把收到的消息原样包一层发回；
// 收到 "arrear" 时回一个欠费错误。文字翻译接口回一个固定结果。
func fakeDashScope(t *testing.T) *httptest.Server {
	up := websocket.Upgrader{}
	mux := http.NewServeMux()
	mux.HandleFunc("/api-ws/v1/realtime", func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer "+serverKey {
			http.Error(w, `{"code":"InvalidApiKey"}`, http.StatusUnauthorized)
			return
		}
		c, err := up.Upgrade(w, r, nil)
		if err != nil {
			return
		}
		defer c.Close()
		c.WriteMessage(websocket.TextMessage, []byte(`{"type":"session.created","model":"`+r.URL.Query().Get("model")+`"}`))
		for {
			_, data, err := c.ReadMessage()
			if err != nil {
				return
			}
			if string(data) == "arrear" {
				c.WriteMessage(websocket.TextMessage,
					[]byte(`{"type":"error","error":{"code":"Arrearage","message":"Access denied, account in arrears"}}`))
				continue
			}
			b, _ := json.Marshal(map[string]string{"type": "echo", "data": string(data)})
			c.WriteMessage(websocket.TextMessage, b)
		}
	})
	mux.HandleFunc("/compatible-mode/v1/chat/completions", func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer "+serverKey {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		w.Write([]byte(`{"choices":[{"message":{"content":"你好"}}]}`))
	})
	ts := httptest.NewServer(mux)
	t.Cleanup(ts.Close)
	return ts
}

type testEnv struct {
	t     *testing.T
	store *Store
	srv   *Server
	ts    *httptest.Server
}

func newEnv(t *testing.T, tweak func(*Config)) *testEnv {
	upstream := fakeDashScope(t)
	store, err := OpenStore(filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { store.Close() })
	cfg := DefaultConfig()
	cfg.UpstreamKey = serverKey
	cfg.UpstreamHTTP = upstream.URL
	cfg.MeterInterval = 50 * time.Millisecond
	if tweak != nil {
		tweak(&cfg)
	}
	srv := NewServer(cfg, store)
	ts := httptest.NewServer(srv.Handler())
	t.Cleanup(ts.Close)
	return &testEnv{t: t, store: store, srv: srv, ts: ts}
}

func (e *testEnv) user(hours float64) (int64, string) {
	id, token, err := e.store.CreateUser("测试", int64(hours*3600), 0)
	if err != nil {
		e.t.Fatal(err)
	}
	return id, token
}

func (e *testEnv) dial(token, model string) (*websocket.Conn, *http.Response, error) {
	u := "ws" + strings.TrimPrefix(e.ts.URL, "http") + "/api-ws/v1/realtime?model=" + model
	return websocket.DefaultDialer.Dial(u, http.Header{"Authorization": {"Bearer " + token}})
}

type event struct {
	Type  string `json:"type"`
	Data  string `json:"data"`
	Error struct {
		Code    string `json:"code"`
		Message string `json:"message"`
	} `json:"error"`
}

func readEvent(t *testing.T, c *websocket.Conn) event {
	t.Helper()
	c.SetReadDeadline(time.Now().Add(5 * time.Second))
	_, data, err := c.ReadMessage()
	if err != nil {
		t.Fatalf("读消息失败：%v", err)
	}
	var ev event
	if err := json.Unmarshal(data, &ev); err != nil {
		t.Fatalf("消息不是 JSON：%s", data)
	}
	return ev
}

// 读到指定类型的事件为止（跳过别的）。
func readUntil(t *testing.T, c *websocket.Conn, match func(event) bool) event {
	t.Helper()
	for i := 0; i < 100; i++ {
		if ev := readEvent(t, c); match(ev) {
			return ev
		}
	}
	t.Fatal("没等到想要的事件")
	return event{}
}

const model38 = "qwen3.8-livetranslate-flash-realtime"

func errorCode(t *testing.T, resp *http.Response) string {
	t.Helper()
	if resp == nil {
		t.Fatal("没有 HTTP 响应")
	}
	var body struct {
		Error struct{ Code string } `json:"error"`
	}
	json.NewDecoder(resp.Body).Decode(&body)
	return body.Error.Code
}

func TestRejectsBadToken(t *testing.T) {
	e := newEnv(t, nil)
	_, resp, err := e.dial("ls_wrong", model38)
	if err == nil {
		t.Fatal("错误的令牌也连上了")
	}
	if resp.StatusCode != 401 || errorCode(t, resp) != codeInvalidToken {
		t.Fatalf("想要 401 %s，得到 %d", codeInvalidToken, resp.StatusCode)
	}
}

func TestRejectsModel(t *testing.T) {
	e := newEnv(t, nil)
	_, token := e.user(1)
	_, resp, err := e.dial(token, "qwen-max")
	if err == nil || resp.StatusCode != 400 || errorCode(t, resp) != codeModel {
		t.Fatalf("不允许的模型应该被拒：err=%v", err)
	}
}

func TestRejectsUsedUpAndDisabled(t *testing.T) {
	e := newEnv(t, nil)
	id, token := e.user(0)
	_, resp, _ := e.dial(token, model38)
	if resp.StatusCode != 403 || errorCode(t, resp) != codeQuotaExceeded {
		t.Fatalf("没时长的账号应该被拒，得到 %d", resp.StatusCode)
	}
	e.store.AddQuota(id, 3600)
	e.store.SetDisabled(id, true)
	_, resp, _ = e.dial(token, model38)
	if resp.StatusCode != 403 || errorCode(t, resp) != codeDisabled {
		t.Fatalf("停用的账号应该被拒，得到 %d", resp.StatusCode)
	}
}

func TestRelaysBothWaysAndMeters(t *testing.T) {
	e := newEnv(t, nil)
	id, token := e.user(1)
	c, _, err := e.dial(token, model38)
	if err != nil {
		t.Fatal(err)
	}
	if ev := readEvent(t, c); ev.Type != "session.created" {
		t.Fatalf("第一条应该是 session.created，得到 %q", ev.Type)
	}
	c.WriteMessage(websocket.TextMessage, []byte(`{"type":"input_audio_buffer.append"}`))
	if ev := readEvent(t, c); ev.Type != "echo" || ev.Data != `{"type":"input_audio_buffer.append"}` {
		t.Fatalf("转发不对：%+v", ev)
	}
	time.Sleep(1200 * time.Millisecond)
	c.WriteMessage(websocket.CloseMessage, websocket.FormatCloseMessage(websocket.CloseNormalClosure, ""))
	c.Close()
	waitFor(t, func() bool { return e.srv.ActiveSessions() == 0 })
	u, _ := e.store.UserByID(id)
	if u.UsedSeconds < 1 || u.UsedSeconds > 3 {
		t.Fatalf("用了约 1.2 秒，应该计 1–2 秒，实际 %d", u.UsedSeconds)
	}
}

func TestStopsWhenQuotaRunsOut(t *testing.T) {
	e := newEnv(t, nil)
	_, token := e.user(1.5 / 3600) // 1.5 秒（存成 1 秒）
	c, _, err := e.dial(token, model38)
	if err != nil {
		t.Fatal(err)
	}
	ev := readUntil(t, c, func(ev event) bool { return ev.Type == "error" && ev.Error.Code != codeQuotaLow })
	if ev.Error.Code != codeQuotaExceeded {
		t.Fatalf("应该提示时长用完，得到 %+v", ev.Error)
	}
	c.SetReadDeadline(time.Now().Add(3 * time.Second))
	_, _, err = c.ReadMessage()
	if !websocket.IsCloseError(err, websocket.ClosePolicyViolation) {
		t.Fatalf("用完后应该断开，得到 %v", err)
	}
}

func TestWarnsWhenQuotaLow(t *testing.T) {
	e := newEnv(t, func(c *Config) { c.WarnSeconds = 3600 })
	_, token := e.user(0.5)
	c, _, err := e.dial(token, model38)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	// 计到第一秒时提醒一次
	go func() {
		for i := 0; i < 30; i++ {
			c.WriteMessage(websocket.TextMessage, []byte("keepalive"))
			time.Sleep(100 * time.Millisecond)
		}
	}()
	ev := readUntil(t, c, func(ev event) bool { return ev.Type == "error" })
	if ev.Error.Code != codeQuotaLow || !strings.Contains(ev.Error.Message, "30 分钟") {
		t.Fatalf("应该提醒剩余约 30 分钟，得到 %+v", ev.Error)
	}
}

func TestNewSessionReplacesOld(t *testing.T) {
	e := newEnv(t, nil)
	_, token := e.user(1)
	first, _, err := e.dial(token, model38)
	if err != nil {
		t.Fatal(err)
	}
	readEvent(t, first)
	second, _, err := e.dial(token, model38)
	if err != nil {
		t.Fatal(err)
	}
	defer second.Close()
	ev := readUntil(t, first, func(ev event) bool { return ev.Type == "error" })
	if ev.Error.Code != codeReplaced {
		t.Fatalf("旧连接应该收到 %s，得到 %+v", codeReplaced, ev.Error)
	}
	if got := readEvent(t, second); got.Type != "session.created" {
		t.Fatalf("新连接应该正常，得到 %q", got.Type)
	}
	waitFor(t, func() bool { return e.srv.ActiveSessions() == 1 })
}

func TestRewritesUpstreamAccountErrors(t *testing.T) {
	e := newEnv(t, nil)
	_, token := e.user(1)
	c, _, err := e.dial(token, model38)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	readEvent(t, c)
	c.WriteMessage(websocket.TextMessage, []byte("arrear"))
	ev := readEvent(t, c)
	if ev.Error.Code != codeUpstream || strings.Contains(strings.ToLower(ev.Error.Message), "arrear") {
		t.Fatalf("欠费错误应该换成统一说法，得到 %+v", ev.Error)
	}
}

func TestUpstreamKeyRejected(t *testing.T) {
	e := newEnv(t, func(c *Config) { c.UpstreamKey = "sk-wrong" })
	_, token := e.user(1)
	_, resp, err := e.dial(token, model38)
	if err == nil || resp.StatusCode != http.StatusBadGateway || errorCode(t, resp) != codeUpstream {
		t.Fatalf("服务器 Key 错时应该回 502 %s", codeUpstream)
	}
}

func chat(t *testing.T, e *testEnv, token, body string) (int, string) {
	t.Helper()
	req, _ := http.NewRequest("POST", e.ts.URL+"/compatible-mode/v1/chat/completions", strings.NewReader(body))
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(resp.Body)
	return resp.StatusCode, string(b)
}

func TestChatNeedsLiveSessionAndAllowedModel(t *testing.T) {
	e := newEnv(t, nil)
	_, token := e.user(1)
	good := `{"model":"qwen-mt-flash","messages":[{"role":"user","content":"안녕"}]}`
	if code, body := chat(t, e, token, good); code != 429 || !strings.Contains(body, codeNoSession) {
		t.Fatalf("没在同传时应该 429 %s，得到 %d %s", codeNoSession, code, body)
	}
	c, _, err := e.dial(token, model38)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	readEvent(t, c)
	if code, body := chat(t, e, token, good); code != 200 || !strings.Contains(body, "你好") {
		t.Fatalf("应该转发成功，得到 %d %s", code, body)
	}
	if code, body := chat(t, e, token, `{"model":"qwen-max","messages":[]}`); code != 400 || !strings.Contains(body, codeModel) {
		t.Fatalf("不允许的模型应该 400，得到 %d %s", code, body)
	}
}

func TestChatRateLimit(t *testing.T) {
	e := newEnv(t, func(c *Config) { c.ChatRate = 0.001; c.ChatBurst = 2 })
	_, token := e.user(1)
	c, _, err := e.dial(token, model38)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	readEvent(t, c)
	good := `{"model":"qwen-mt-flash","messages":[{"role":"user","content":"a"}]}`
	chat(t, e, token, good)
	chat(t, e, token, good)
	if code, body := chat(t, e, token, good); code != 429 || !strings.Contains(body, codeRateLimited) {
		t.Fatalf("第三次应该被限速，得到 %d %s", code, body)
	}
}

func TestMe(t *testing.T) {
	e := newEnv(t, nil)
	_, token := e.user(2)
	req, _ := http.NewRequest("GET", e.ts.URL+"/v1/me", nil)
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	var me struct {
		Remaining int64 `json:"remaining_seconds"`
	}
	json.NewDecoder(resp.Body).Decode(&me)
	if me.Remaining != 7200 {
		t.Fatalf("剩余应该是 7200 秒，得到 %d", me.Remaining)
	}
}

func waitFor(t *testing.T, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		if cond() {
			return
		}
		time.Sleep(20 * time.Millisecond)
	}
	t.Fatal("等待超时")
}
