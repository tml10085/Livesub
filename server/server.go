package main

import (
	"encoding/json"
	"errors"
	"log"
	"net/http"
	"strings"
	"sync"
	"time"
)

// Config 是服务器设置，见 main.go 里的环境变量。
type Config struct {
	Listen         string
	DBPath         string
	UpstreamKey    string // 百炼 API Key，只放在服务器上
	UpstreamHTTP   string // https://dashscope.aliyuncs.com
	RealtimeModels map[string]bool
	ChatModels     map[string]bool
	MaxSessions    int           // 每个账号同时能开几路同传；超出时踢掉最早的一路
	MeterInterval  time.Duration // 多久记一次用量、检查一次额度
	IdleTimeout    time.Duration // 手机这么久没任何消息（含心跳回应）就当它断了，停止计时
	PingInterval   time.Duration
	WarnSeconds    int64 // 剩余时长低于它时提醒一次
	ChatRate       float64
	ChatBurst      float64
	MaxChatBody    int64
}

func DefaultConfig() Config {
	return Config{
		Listen:       "127.0.0.1:8080",
		DBPath:       "livesub.db",
		UpstreamHTTP: "https://dashscope.aliyuncs.com",
		RealtimeModels: setOf(
			"qwen3.8-livetranslate-flash-realtime",
			"qwen3.5-livetranslate-flash-realtime",
		),
		ChatModels:    setOf("qwen-mt-flash"),
		MaxSessions:   1,
		MeterInterval: 10 * time.Second,
		IdleTimeout:   45 * time.Second,
		PingInterval:  15 * time.Second,
		WarnSeconds:   300,
		ChatRate:      2,
		ChatBurst:     4,
		MaxChatBody:   16 << 10,
	}
}

func setOf(items ...string) map[string]bool {
	m := map[string]bool{}
	for _, it := range items {
		if it = strings.TrimSpace(it); it != "" {
			m[it] = true
		}
	}
	return m
}

// Server 处理 App 的请求，转发给百炼。
type Server struct {
	cfg   Config
	store *Store
	http  *http.Client

	mu       sync.Mutex
	sessions map[int64][]*liveSession // 按账号：正在进行的同传，最早的在前
	buckets  map[int64]*bucket        // 按账号：文字翻译的限速
	wg       sync.WaitGroup           // 正在进行的同传，关服务器时等它们记完用量
}

func NewServer(cfg Config, store *Store) *Server {
	return &Server{
		cfg:      cfg,
		store:    store,
		http:     &http.Client{Timeout: 15 * time.Second},
		sessions: map[int64][]*liveSession{},
		buckets:  map[int64]*bucket{},
	}
}

func (s *Server) Handler() http.Handler {
	mux := http.NewServeMux()
	// 路径和百炼一样，App 只需要换域名和 Key
	mux.HandleFunc("GET /api-ws/v1/realtime", s.handleRealtime)
	mux.HandleFunc("POST /compatible-mode/v1/chat/completions", s.handleChat)
	mux.HandleFunc("GET /v1/me", s.handleMe)
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, r *http.Request) {
		w.Write([]byte("ok\n"))
	})
	return mux
}

// 错误码都以 Livesub 开头，App 据此认出是这个服务器的提示，把 message 直接显示给用户。
const (
	codeInvalidToken  = "LivesubInvalidToken"
	codeDisabled      = "LivesubDisabled"
	codeExpired       = "LivesubExpired"
	codeQuotaExceeded = "LivesubQuotaExceeded"
	codeQuotaLow      = "LivesubQuotaLow"
	codeModel         = "LivesubModelNotAllowed"
	codeReplaced      = "LivesubReplaced"
	codeUpstream      = "LivesubUpstream"
	codeRateLimited   = "LivesubRateLimited"
	codeNoSession     = "LivesubNoSession"
	codeBadRequest    = "LivesubBadRequest"
	codeInternal      = "LivesubInternal"
)

type apiError struct {
	status  int
	code    string
	message string
}

func (e *apiError) Error() string { return e.code + ": " + e.message }

func errorBody(code, message string) map[string]any {
	return map[string]any{"error": map[string]string{"code": code, "message": message}}
}

func writeError(w http.ResponseWriter, e *apiError) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(e.status)
	json.NewEncoder(w).Encode(errorBody(e.code, e.message))
}

// authenticate 读 Authorization: Bearer <令牌>，检查账号能不能用。
func (s *Server) authenticate(r *http.Request) (*User, *apiError) {
	auth := r.Header.Get("Authorization")
	token, ok := strings.CutPrefix(auth, "Bearer ")
	token = strings.TrimSpace(token)
	if !ok || token == "" {
		return nil, &apiError{http.StatusUnauthorized, codeInvalidToken, "没有填账号令牌。"}
	}
	user, err := s.store.UserByToken(token)
	if errors.Is(err, ErrNotFound) {
		return nil, &apiError{http.StatusUnauthorized, codeInvalidToken, "账号令牌无效，请检查是否填对。"}
	}
	if err != nil {
		log.Printf("查询账号失败：%v", err)
		return nil, &apiError{http.StatusInternalServerError, codeInternal, "服务器出错，请稍后再试。"}
	}
	if user.Disabled {
		return nil, &apiError{http.StatusForbidden, codeDisabled, "这个账号已停用。"}
	}
	if user.Expired(time.Now()) {
		return nil, &apiError{http.StatusForbidden, codeExpired, "账号已过期，请续费。"}
	}
	if user.Remaining() <= 0 {
		return nil, &apiError{http.StatusForbidden, codeQuotaExceeded, "翻译时长已用完，请续费。"}
	}
	return user, nil
}

func (s *Server) handleMe(w http.ResponseWriter, r *http.Request) {
	auth := r.Header.Get("Authorization")
	token := strings.TrimSpace(strings.TrimPrefix(auth, "Bearer "))
	user, err := s.store.UserByToken(token)
	if err != nil {
		writeError(w, &apiError{http.StatusUnauthorized, codeInvalidToken, "账号令牌无效，请检查是否填对。"})
		return
	}
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	json.NewEncoder(w).Encode(map[string]any{
		"name":              user.Name,
		"quota_seconds":     user.QuotaSeconds,
		"used_seconds":      user.UsedSeconds,
		"remaining_seconds": max(user.Remaining(), 0),
		"expires_at":        user.ExpiresAt,
		"disabled":          user.Disabled,
	})
}

// ---- 每个账号正在进行的同传 ----

// register 登记一路新同传。超出每个账号的上限时，踢掉最早的那一路：
// 手机换网络时旧连接常常还没断干净，新连接不能因此被拒。
func (s *Server) register(ls *liveSession) {
	s.mu.Lock()
	list := append(s.sessions[ls.user.ID], ls)
	var kicked []*liveSession
	for len(list) > max(s.cfg.MaxSessions, 1) {
		kicked = append(kicked, list[0])
		list = list[1:]
	}
	s.sessions[ls.user.ID] = list
	s.mu.Unlock()
	for _, old := range kicked {
		old.kick(codeReplaced, "这个账号在别处开始了翻译，这里已停止。")
	}
}

func (s *Server) unregister(ls *liveSession) {
	s.mu.Lock()
	defer s.mu.Unlock()
	list := s.sessions[ls.user.ID]
	for i, it := range list {
		if it == ls {
			list = append(list[:i:i], list[i+1:]...)
			break
		}
	}
	if len(list) == 0 {
		delete(s.sessions, ls.user.ID)
	} else {
		s.sessions[ls.user.ID] = list
	}
}

func (s *Server) hasSession(userID int64) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return len(s.sessions[userID]) > 0
}

// ActiveSessions 返回正在进行的同传路数（日志用）。
func (s *Server) ActiveSessions() int {
	s.mu.Lock()
	defer s.mu.Unlock()
	n := 0
	for _, list := range s.sessions {
		n += len(list)
	}
	return n
}
