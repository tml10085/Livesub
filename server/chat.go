package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net/http"
	"time"
)

// handleChat 转发文字翻译（App 的「临时译文」）。只允许指定的模型，并限速，
// 而且只在这个账号正在同传时可用：不让令牌被拿去当通用的翻译接口。
func (s *Server) handleChat(w http.ResponseWriter, r *http.Request) {
	user, e := s.authenticate(r)
	if e != nil {
		writeError(w, e)
		return
	}
	// 用 429：App 遇到 429 会暂停几秒再试，刚开始翻译、同传还没连上时不会因此停用临时译文
	if !s.hasSession(user.ID) {
		writeError(w, &apiError{http.StatusTooManyRequests, codeNoSession, "同传还没有连上。"})
		return
	}
	if !s.allowChat(user.ID) {
		writeError(w, &apiError{http.StatusTooManyRequests, codeRateLimited, "请求太频繁。"})
		return
	}
	body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, s.cfg.MaxChatBody))
	if err != nil {
		var tooBig *http.MaxBytesError
		if errors.As(err, &tooBig) {
			writeError(w, &apiError{http.StatusRequestEntityTooLarge, codeBadRequest, "要翻译的文字太长。"})
		} else {
			writeError(w, &apiError{http.StatusBadRequest, codeBadRequest, "请求不完整。"})
		}
		return
	}
	var req struct {
		Model  string `json:"model"`
		Stream bool   `json:"stream"`
	}
	if err := json.Unmarshal(body, &req); err != nil {
		writeError(w, &apiError{http.StatusBadRequest, codeBadRequest, "请求格式不对。"})
		return
	}
	if !s.cfg.ChatModels[req.Model] {
		writeError(w, &apiError{http.StatusBadRequest, codeModel, "服务器不提供模型 " + req.Model + "。"})
		return
	}
	if req.Stream {
		writeError(w, &apiError{http.StatusBadRequest, codeBadRequest, "不支持流式输出。"})
		return
	}

	upReq, err := http.NewRequestWithContext(r.Context(), http.MethodPost,
		s.cfg.UpstreamHTTP+"/compatible-mode/v1/chat/completions", bytes.NewReader(body))
	if err != nil {
		writeError(w, &apiError{http.StatusInternalServerError, codeInternal, "服务器出错。"})
		return
	}
	upReq.Header.Set("Content-Type", "application/json")
	upReq.Header.Set("Authorization", "Bearer "+s.cfg.UpstreamKey)
	resp, err := s.http.Do(upReq)
	if err != nil {
		log.Printf("账号 %d 文字翻译连百炼失败：%v", user.ID, err)
		writeError(w, &apiError{http.StatusBadGateway, codeUpstream, "服务器暂时连不上通义千问。"})
		return
	}
	defer resp.Body.Close()
	respBody, err := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if err != nil {
		writeError(w, &apiError{http.StatusBadGateway, codeUpstream, "通义千问没有完整回应。"})
		return
	}
	if err := s.store.CountChat(user.ID, time.Now().Format("2006-01-02")); err != nil {
		log.Printf("记录文字翻译次数失败：%v", err)
	}
	if resp.StatusCode == http.StatusUnauthorized || resp.StatusCode == http.StatusForbidden {
		// 服务器自己的 Key 有问题，不能让 App 以为是用户的令牌错了
		log.Printf("百炼拒绝服务器的 Key（文字翻译）：HTTP %d %s", resp.StatusCode, respBody)
		writeError(w, &apiError{http.StatusBadGateway, codeUpstream, "服务暂时不可用。"})
		return
	}
	if ct := resp.Header.Get("Content-Type"); ct != "" {
		w.Header().Set("Content-Type", ct)
	}
	w.WriteHeader(resp.StatusCode)
	w.Write(respBody)
}

// bucket 是令牌桶：平均每秒 ChatRate 次，最多连续 ChatBurst 次。
type bucket struct {
	tokens float64
	last   time.Time
}

func (s *Server) allowChat(userID int64) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := time.Now()
	b, ok := s.buckets[userID]
	if !ok {
		b = &bucket{tokens: s.cfg.ChatBurst, last: now}
		s.buckets[userID] = b
	}
	b.tokens = min(s.cfg.ChatBurst, b.tokens+now.Sub(b.last).Seconds()*s.cfg.ChatRate)
	b.last = now
	if b.tokens < 1 {
		return false
	}
	b.tokens--
	return true
}
