package main

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"

	"github.com/gorilla/websocket"
)

var upgrader = websocket.Upgrader{
	ReadBufferSize:  16 << 10,
	WriteBufferSize: 16 << 10,
	// App 不是浏览器，不带 Origin；靠令牌鉴权
	CheckOrigin: func(r *http.Request) bool { return true },
}

// wsBase 把 https://host 变成 wss://host。
func wsBase(httpBase string) string {
	switch {
	case strings.HasPrefix(httpBase, "https://"):
		return "wss://" + strings.TrimPrefix(httpBase, "https://")
	case strings.HasPrefix(httpBase, "http://"):
		return "ws://" + strings.TrimPrefix(httpBase, "http://")
	}
	return httpBase
}

// handleRealtime：App 连到这里，服务器用自己的 Key 连百炼同传，两边原样转发，同时计时。
func (s *Server) handleRealtime(w http.ResponseWriter, r *http.Request) {
	user, e := s.authenticate(r)
	if e != nil {
		writeError(w, e)
		return
	}
	model := r.URL.Query().Get("model")
	if !s.cfg.RealtimeModels[model] {
		writeError(w, &apiError{http.StatusBadRequest, codeModel, "服务器不提供模型 " + model + "。"})
		return
	}

	// 先连上百炼再接受 App 的连接：连不上时可以用普通 HTTP 错误告诉 App
	upURL := wsBase(s.cfg.UpstreamHTTP) + "/api-ws/v1/realtime?model=" + url.QueryEscape(model)
	dialer := websocket.Dialer{HandshakeTimeout: 10 * time.Second, Proxy: http.ProxyFromEnvironment}
	up, resp, err := dialer.DialContext(r.Context(), upURL, http.Header{
		"Authorization": {"Bearer " + s.cfg.UpstreamKey},
	})
	if err != nil {
		detail := err.Error()
		if resp != nil {
			body, _ := io.ReadAll(io.LimitReader(resp.Body, 500))
			resp.Body.Close()
			detail = fmt.Sprintf("HTTP %d %s", resp.StatusCode, bytes.TrimSpace(body))
		}
		log.Printf("账号 %d 连百炼失败：%s", user.ID, detail)
		writeError(w, &apiError{http.StatusBadGateway, codeUpstream, "服务器暂时连不上通义千问，请稍后再试。"})
		return
	}

	client, err := upgrader.Upgrade(w, r, nil)
	if err != nil {
		up.Close()
		return // Upgrade 已经回了错误
	}

	s.wg.Add(1)
	defer s.wg.Done()
	ls := &liveSession{
		server:    s,
		user:      user,
		model:     model,
		client:    client,
		up:        up,
		done:      make(chan struct{}),
		lastMeter: time.Now(),
	}
	sessionID, err := s.store.StartSession(user.ID, model)
	if err != nil {
		log.Printf("记录会话失败：%v", err)
	}
	s.register(ls)
	log.Printf("会话 %d 开始：账号 %d（%s），%s，剩余 %d 秒，在线 %d 路",
		sessionID, user.ID, user.Name, model, user.Remaining(), s.ActiveSessions())

	ls.run()

	s.unregister(ls)
	if err := s.store.EndSession(sessionID, ls.billed, ls.reason); err != nil {
		log.Printf("记录会话结束失败：%v", err)
	}
	log.Printf("会话 %d 结束：账号 %d，计 %d 秒，原因：%s", sessionID, user.ID, ls.billed, ls.reason)
}

// liveSession 是一路正在进行的同传。
type liveSession struct {
	server *Server
	user   *User
	model  string
	client *websocket.Conn // 手机
	up     *websocket.Conn // 百炼

	writeMu sync.Mutex // 发给手机的消息有两处来源：转发的和服务器自己的提示

	done      chan struct{}
	closeOnce sync.Once
	reason    string

	// 计时：只在 run 的循环里改
	lastMeter time.Time
	carry     time.Duration // 不足一秒的部分留到下次
	billed    int64
	warned    bool
}

func (ls *liveSession) finish(reason string) {
	ls.closeOnce.Do(func() {
		ls.reason = reason
		close(ls.done)
	})
}

// kick 由别的 goroutine 调用：告诉手机原因后结束这一路。
func (ls *liveSession) kick(code, message string) {
	go func() {
		ls.sendError(code, message)
		ls.closeClient(websocket.ClosePolicyViolation, code)
		ls.finish(message)
	}()
}

func (ls *liveSession) writeClient(messageType int, data []byte) error {
	ls.writeMu.Lock()
	defer ls.writeMu.Unlock()
	// 手机那头断了但 TCP 还没发现时，写会卡住；最多等 10 秒
	ls.client.SetWriteDeadline(time.Now().Add(10 * time.Second))
	return ls.client.WriteMessage(messageType, data)
}

// sendError 用和百炼一样的 error 事件格式给手机发提示，App 不用改协议就能显示。
func (ls *liveSession) sendError(code, message string) {
	b, _ := json.Marshal(map[string]any{
		"type":  "error",
		"error": map[string]string{"code": code, "message": message},
	})
	if err := ls.writeClient(websocket.TextMessage, b); err != nil {
		log.Printf("账号 %d 发提示失败：%v", ls.user.ID, err)
	}
}

func (ls *liveSession) closeClient(code int, text string) {
	ls.client.WriteControl(websocket.CloseMessage, websocket.FormatCloseMessage(code, text),
		time.Now().Add(2*time.Second))
}

func (ls *liveSession) run() {
	cfg := ls.server.cfg
	ls.client.SetReadLimit(1 << 20)
	ls.up.SetReadLimit(4 << 20)
	extend := func() { ls.client.SetReadDeadline(time.Now().Add(cfg.IdleTimeout)) }
	extend()
	ls.client.SetPongHandler(func(string) error { extend(); return nil })

	var pumps sync.WaitGroup
	pumps.Add(2)
	go func() {
		defer pumps.Done()
		ls.pumpFromClient(extend)
	}()
	go func() {
		defer pumps.Done()
		ls.pumpFromUpstream()
	}()

	meter := time.NewTicker(cfg.MeterInterval)
	ping := time.NewTicker(cfg.PingInterval)
	defer meter.Stop()
	defer ping.Stop()
loop:
	for {
		select {
		case <-ls.done:
			break loop
		case <-meter.C:
			ls.meter(false)
		case <-ping.C:
			// 手机（OkHttp）会自动回应心跳；回应也会延长等待时间
			ls.client.WriteControl(websocket.PingMessage, nil, time.Now().Add(5*time.Second))
		}
	}
	ls.meter(true)
	ls.client.Close()
	ls.up.Close()
	pumps.Wait()
}

// meter 把上次以来的时长记到账号上；final 时不足一秒按一秒算。
func (ls *liveSession) meter(final bool) {
	now := time.Now()
	ls.carry += now.Sub(ls.lastMeter)
	ls.lastMeter = now
	secs := int64(ls.carry / time.Second)
	ls.carry -= time.Duration(secs) * time.Second
	if final && ls.carry > 0 {
		secs++
		ls.carry = 0
	}
	if secs == 0 {
		return
	}
	usage, err := ls.server.store.AddUsage(ls.user.ID, secs)
	if err != nil {
		log.Printf("账号 %d 记用量失败：%v", ls.user.ID, err)
		return
	}
	ls.billed += secs
	if final {
		return
	}
	switch {
	case usage.Disabled:
		ls.stop(codeDisabled, "这个账号已停用。")
	case usage.ExpiresAt > 0 && now.Unix() >= usage.ExpiresAt:
		ls.stop(codeExpired, "账号已过期，请续费。")
	case usage.Remaining <= 0:
		ls.stop(codeQuotaExceeded, "翻译时长已用完，请续费。")
	case usage.Remaining <= ls.server.cfg.WarnSeconds && !ls.warned:
		ls.warned = true
		mins := (usage.Remaining + 59) / 60
		ls.sendError(codeQuotaLow, fmt.Sprintf("剩余翻译时长约 %d 分钟。", mins))
	}
}

func (ls *liveSession) stop(code, message string) {
	ls.sendError(code, message)
	ls.closeClient(websocket.ClosePolicyViolation, code)
	ls.finish(message)
}

func (ls *liveSession) pumpFromClient(extend func()) {
	for {
		mt, data, err := ls.client.ReadMessage()
		if err != nil {
			if ce, ok := err.(*websocket.CloseError); ok {
				ls.up.WriteControl(websocket.CloseMessage, websocket.FormatCloseMessage(ce.Code, ce.Text),
					time.Now().Add(2*time.Second))
				ls.finish(fmt.Sprintf("手机关闭连接（%d）", ce.Code))
			} else {
				ls.finish("手机断开：" + err.Error())
			}
			return
		}
		extend()
		if err := ls.up.WriteMessage(mt, data); err != nil {
			ls.finish("发给百炼失败：" + err.Error())
			return
		}
	}
}

func (ls *liveSession) pumpFromUpstream() {
	for {
		mt, data, err := ls.up.ReadMessage()
		if err != nil {
			if ce, ok := err.(*websocket.CloseError); ok {
				ls.closeClient(ce.Code, ce.Text)
				ls.finish(fmt.Sprintf("百炼关闭连接（%d %s）", ce.Code, ce.Text))
			} else {
				ls.finish("百炼断开：" + err.Error())
			}
			return
		}
		if mt == websocket.TextMessage {
			data = ls.rewriteUpstreamError(data)
		}
		if err := ls.writeClient(mt, data); err != nil {
			ls.finish("发给手机失败：" + err.Error())
			return
		}
	}
}

// 这些错误是服务器自己的 Key 或账户出了问题，不是用户的错：换成统一的说法，原文记在服务器日志里。
var upstreamAccountErrors = []string{"arrearage", "invalidapikey", "invalid api-key", "invalid api key", "accessdenied"}

func (ls *liveSession) rewriteUpstreamError(data []byte) []byte {
	if !bytes.Contains(data, []byte(`"error"`)) {
		return data
	}
	lower := bytes.ToLower(data)
	for _, marker := range upstreamAccountErrors {
		if bytes.Contains(lower, []byte(marker)) {
			log.Printf("百炼账户错误（账号 %d）：%s", ls.user.ID, data)
			b, _ := json.Marshal(map[string]any{
				"type": "error",
				"error": map[string]string{
					"code":    codeUpstream,
					"message": "服务暂时不可用，请稍后再试或联系客服。",
				},
			})
			return b
		}
	}
	return data
}

// CloseAll 在服务器关闭时结束所有同传，让用量记进数据库。
func (s *Server) CloseAll(timeout time.Duration) {
	s.mu.Lock()
	var all []*liveSession
	for _, list := range s.sessions {
		all = append(all, list...)
	}
	s.mu.Unlock()
	for _, ls := range all {
		ls.closeClient(websocket.CloseGoingAway, "server restart")
		ls.finish("服务器重启")
	}
	done := make(chan struct{})
	go func() {
		s.wg.Wait()
		close(done)
	}()
	select {
	case <-done:
	case <-time.After(timeout):
		log.Printf("等待会话结束超时")
	}
}
