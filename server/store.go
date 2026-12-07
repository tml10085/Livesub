package main

import (
	"crypto/rand"
	"crypto/sha256"
	"database/sql"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"slices"
	"time"

	_ "modernc.org/sqlite"
)

// Store 保存账号和用量。用 SQLite：一个文件，备份时复制它就行。
type Store struct {
	db *sql.DB
}

// User 是一个账号。时长都按秒算。
type User struct {
	ID           int64
	Name         string
	QuotaSeconds int64
	UsedSeconds  int64
	ExpiresAt    int64 // Unix 秒，0 = 不过期
	Disabled     bool
	CreatedAt    int64
	LastUsedAt   int64
}

// Remaining 是还能用多少秒（可能为负：最后一段超出一点）。
func (u *User) Remaining() int64 { return u.QuotaSeconds - u.UsedSeconds }

// Expired 判断账号是否过期。
func (u *User) Expired(now time.Time) bool { return u.ExpiresAt > 0 && now.Unix() >= u.ExpiresAt }

var ErrNotFound = errors.New("not found")

const schema = `
CREATE TABLE IF NOT EXISTS users (
	id            INTEGER PRIMARY KEY AUTOINCREMENT,
	name          TEXT    NOT NULL,
	token_hash    TEXT    NOT NULL UNIQUE,
	quota_seconds INTEGER NOT NULL DEFAULT 0,
	used_seconds  INTEGER NOT NULL DEFAULT 0,
	expires_at    INTEGER NOT NULL DEFAULT 0,
	disabled      INTEGER NOT NULL DEFAULT 0,
	created_at    INTEGER NOT NULL,
	last_used_at  INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS sessions (
	id         INTEGER PRIMARY KEY AUTOINCREMENT,
	user_id    INTEGER NOT NULL,
	model      TEXT    NOT NULL,
	started_at INTEGER NOT NULL,
	ended_at   INTEGER NOT NULL DEFAULT 0,
	seconds    INTEGER NOT NULL DEFAULT 0,
	end_reason TEXT    NOT NULL DEFAULT ''
);
CREATE INDEX IF NOT EXISTS sessions_started ON sessions(started_at);
CREATE TABLE IF NOT EXISTS chat_usage (
	user_id  INTEGER NOT NULL,
	day      TEXT    NOT NULL,
	requests INTEGER NOT NULL DEFAULT 0,
	PRIMARY KEY (user_id, day)
);
`

func OpenStore(path string) (*Store, error) {
	// WAL：读写互不阻塞；busy_timeout：偶尔同时写时等一下而不是报错
	db, err := sql.Open("sqlite", "file:"+path+"?_pragma=journal_mode(WAL)&_pragma=busy_timeout(5000)&_pragma=foreign_keys(1)")
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(1) // SQLite 只有一个写者，排队比互相等锁简单
	if _, err := db.Exec(schema); err != nil {
		db.Close()
		return nil, fmt.Errorf("初始化数据库失败：%w", err)
	}
	return &Store{db: db}, nil
}

func (s *Store) Close() error { return s.db.Close() }

// 令牌只存 SHA-256，数据库泄露也拿不到能用的令牌。
func hashToken(token string) string {
	sum := sha256.Sum256([]byte(token))
	return hex.EncodeToString(sum[:])
}

func newToken() (string, error) {
	b := make([]byte, 24)
	if _, err := rand.Read(b); err != nil {
		return "", err
	}
	return "ls_" + base64.RawURLEncoding.EncodeToString(b), nil
}

// CreateUser 新建账号，返回令牌（只在这时能看到明文）。
func (s *Store) CreateUser(name string, quotaSeconds, expiresAt int64) (int64, string, error) {
	token, err := newToken()
	if err != nil {
		return 0, "", err
	}
	res, err := s.db.Exec(
		`INSERT INTO users (name, token_hash, quota_seconds, expires_at, created_at) VALUES (?, ?, ?, ?, ?)`,
		name, hashToken(token), quotaSeconds, expiresAt, time.Now().Unix(),
	)
	if err != nil {
		return 0, "", err
	}
	id, _ := res.LastInsertId()
	return id, token, nil
}

// ResetToken 换一个新令牌，旧的立即失效。
func (s *Store) ResetToken(id int64) (string, error) {
	token, err := newToken()
	if err != nil {
		return "", err
	}
	if err := s.execOne(`UPDATE users SET token_hash = ? WHERE id = ?`, hashToken(token), id); err != nil {
		return "", err
	}
	return token, nil
}

const userColumns = `id, name, quota_seconds, used_seconds, expires_at, disabled, created_at, last_used_at`

func scanUser(row interface{ Scan(...any) error }) (*User, error) {
	var u User
	var disabled int
	err := row.Scan(&u.ID, &u.Name, &u.QuotaSeconds, &u.UsedSeconds, &u.ExpiresAt, &disabled, &u.CreatedAt, &u.LastUsedAt)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, ErrNotFound
	}
	if err != nil {
		return nil, err
	}
	u.Disabled = disabled != 0
	return &u, nil
}

func (s *Store) UserByToken(token string) (*User, error) {
	return scanUser(s.db.QueryRow(`SELECT `+userColumns+` FROM users WHERE token_hash = ?`, hashToken(token)))
}

func (s *Store) UserByID(id int64) (*User, error) {
	return scanUser(s.db.QueryRow(`SELECT `+userColumns+` FROM users WHERE id = ?`, id))
}

func (s *Store) ListUsers() ([]*User, error) {
	rows, err := s.db.Query(`SELECT ` + userColumns + ` FROM users ORDER BY id`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var users []*User
	for rows.Next() {
		u, err := scanUser(rows)
		if err != nil {
			return nil, err
		}
		users = append(users, u)
	}
	return users, rows.Err()
}

// Usage 是记完一笔用量后账号的状态，同传进行中据此决定要不要停。
type Usage struct {
	Remaining int64
	Disabled  bool
	ExpiresAt int64
}

// AddUsage 记一笔用量（秒），返回记完后的账号状态。
func (s *Store) AddUsage(userID, seconds int64) (Usage, error) {
	var u Usage
	var disabled int
	err := s.db.QueryRow(
		`UPDATE users SET used_seconds = used_seconds + ?, last_used_at = ? WHERE id = ?
		 RETURNING quota_seconds - used_seconds, disabled, expires_at`,
		seconds, time.Now().Unix(), userID,
	).Scan(&u.Remaining, &disabled, &u.ExpiresAt)
	if errors.Is(err, sql.ErrNoRows) {
		return u, ErrNotFound
	}
	u.Disabled = disabled != 0
	return u, err
}

func (s *Store) AddQuota(id, seconds int64) error {
	return s.execOne(`UPDATE users SET quota_seconds = quota_seconds + ? WHERE id = ?`, seconds, id)
}

// ResetUsage 把已用时长清零（例如每月续费时）。
func (s *Store) ResetUsage(id int64) error {
	return s.execOne(`UPDATE users SET used_seconds = 0 WHERE id = ?`, id)
}

func (s *Store) SetQuota(id, seconds int64) error {
	return s.execOne(`UPDATE users SET quota_seconds = ? WHERE id = ?`, seconds, id)
}

func (s *Store) SetExpiry(id, expiresAt int64) error {
	return s.execOne(`UPDATE users SET expires_at = ? WHERE id = ?`, expiresAt, id)
}

func (s *Store) SetDisabled(id int64, disabled bool) error {
	v := 0
	if disabled {
		v = 1
	}
	return s.execOne(`UPDATE users SET disabled = ? WHERE id = ?`, v, id)
}

func (s *Store) execOne(query string, args ...any) error {
	res, err := s.db.Exec(query, args...)
	if err != nil {
		return err
	}
	if n, _ := res.RowsAffected(); n == 0 {
		return ErrNotFound
	}
	return nil
}

func (s *Store) StartSession(userID int64, model string) (int64, error) {
	res, err := s.db.Exec(`INSERT INTO sessions (user_id, model, started_at) VALUES (?, ?, ?)`,
		userID, model, time.Now().Unix())
	if err != nil {
		return 0, err
	}
	return res.LastInsertId()
}

func (s *Store) EndSession(id, seconds int64, reason string) error {
	_, err := s.db.Exec(`UPDATE sessions SET ended_at = ?, seconds = ?, end_reason = ? WHERE id = ?`,
		time.Now().Unix(), seconds, reason, id)
	return err
}

func (s *Store) CountChat(userID int64, day string) error {
	_, err := s.db.Exec(
		`INSERT INTO chat_usage (user_id, day, requests) VALUES (?, ?, 1)
		 ON CONFLICT (user_id, day) DO UPDATE SET requests = requests + 1`,
		userID, day,
	)
	return err
}

// DayStat 是一天的汇总，用来和百炼账单对账。
type DayStat struct {
	Day          string
	Sessions     int64
	Users        int64
	Seconds      int64
	ChatRequests int64
}

// Stats 按天汇总最近 days 天（服务器本地时区）。
func (s *Store) Stats(days int) ([]DayStat, error) {
	since := time.Now().AddDate(0, 0, -days+1)
	since = time.Date(since.Year(), since.Month(), since.Day(), 0, 0, 0, 0, time.Local)
	rows, err := s.db.Query(
		`SELECT date(started_at, 'unixepoch', 'localtime') AS day, COUNT(*), COUNT(DISTINCT user_id), SUM(seconds)
		 FROM sessions WHERE started_at >= ? GROUP BY day ORDER BY day`, since.Unix())
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	byDay := map[string]*DayStat{}
	var order []string
	for rows.Next() {
		var d DayStat
		if err := rows.Scan(&d.Day, &d.Sessions, &d.Users, &d.Seconds); err != nil {
			return nil, err
		}
		byDay[d.Day] = &d
		order = append(order, d.Day)
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	chat, err := s.db.Query(`SELECT day, SUM(requests) FROM chat_usage WHERE day >= ? GROUP BY day`,
		since.Format("2006-01-02"))
	if err != nil {
		return nil, err
	}
	defer chat.Close()
	for chat.Next() {
		var day string
		var n int64
		if err := chat.Scan(&day, &n); err != nil {
			return nil, err
		}
		d, ok := byDay[day]
		if !ok {
			d = &DayStat{Day: day}
			byDay[day] = d
			order = append(order, day)
		}
		d.ChatRequests = n
	}
	out := make([]DayStat, 0, len(order))
	for _, day := range sortedUnique(order) {
		out = append(out, *byDay[day])
	}
	return out, chat.Err()
}

func sortedUnique(in []string) []string {
	// 日期字符串 YYYY-MM-DD 按字典序排就是按时间排
	slices.Sort(in)
	return slices.Compact(in)
}
