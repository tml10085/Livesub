// livesub-server：Livesub 的中转服务器。
//
// App 用账号令牌连到这里，服务器用自己的百炼 API Key 转发给通义千问，并按秒计时。
// 用法见 server/README.md。
package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"log"
	"net/http"
	"os"
	"os/signal"
	"strconv"
	"strings"
	"syscall"
	"text/tabwriter"
	"time"
)

const usage = `用法：
  livesub-server serve                         启动服务（设置见环境变量）
  livesub-server user add -name 名字 -hours 10 [-days 30]
                                               新建账号，打印令牌（只显示这一次）
  livesub-server user list                     列出所有账号
  livesub-server user hours -id 1 -hours 5     加时长（负数为减）
  livesub-server user renew -id 1 -hours 10 -days 30
                                               续费：已用清零，总时长设为 10 小时，30 天后到期
  livesub-server user expire -id 1 -days 30    设置到期时间（从现在起几天；0 = 不过期）
  livesub-server user disable -id 1            停用（正在进行的翻译最多 10 秒内停止）
  livesub-server user enable -id 1             恢复
  livesub-server user token -id 1              换新令牌，旧的立即失效
  livesub-server stats [-days 14]              按天统计时长，用来和百炼账单对账

所有命令都可以加 -db 指定数据库文件（默认读环境变量 LIVESUB_DB，再默认 livesub.db）。

环境变量（serve 用）：
  LIVESUB_DASHSCOPE_KEY    百炼 API Key（必填）
  LIVESUB_LISTEN           监听地址，默认 127.0.0.1:8080（前面用 Caddy 加 HTTPS）
  LIVESUB_UPSTREAM         百炼地址，默认 https://dashscope.aliyuncs.com
  LIVESUB_MAX_SESSIONS     每个账号同时几路翻译，默认 1
  LIVESUB_REALTIME_MODELS  允许的同传模型，逗号分隔
  LIVESUB_CHAT_MODELS      允许的文字翻译模型，逗号分隔，默认 qwen-mt-flash
`

func main() {
	log.SetFlags(log.LstdFlags)
	if len(os.Args) < 2 {
		fmt.Fprint(os.Stderr, usage)
		os.Exit(2)
	}
	var err error
	switch os.Args[1] {
	case "serve":
		err = cmdServe(os.Args[2:])
	case "user":
		err = cmdUser(os.Args[2:])
	case "stats":
		err = cmdStats(os.Args[2:])
	case "help", "-h", "--help":
		fmt.Print(usage)
	default:
		fmt.Fprint(os.Stderr, usage)
		os.Exit(2)
	}
	if err != nil {
		fmt.Fprintln(os.Stderr, "错误：", err)
		os.Exit(1)
	}
}

func defaultDB() string {
	if v := os.Getenv("LIVESUB_DB"); v != "" {
		return v
	}
	return "livesub.db"
}

func cmdServe(args []string) error {
	fs := flag.NewFlagSet("serve", flag.ExitOnError)
	db := fs.String("db", defaultDB(), "数据库文件")
	fs.Parse(args)

	cfg := DefaultConfig()
	cfg.DBPath = *db
	cfg.UpstreamKey = strings.TrimSpace(os.Getenv("LIVESUB_DASHSCOPE_KEY"))
	if cfg.UpstreamKey == "" {
		return errors.New("没有设置 LIVESUB_DASHSCOPE_KEY（百炼 API Key）")
	}
	if v := os.Getenv("LIVESUB_LISTEN"); v != "" {
		cfg.Listen = v
	}
	if v := os.Getenv("LIVESUB_UPSTREAM"); v != "" {
		cfg.UpstreamHTTP = strings.TrimRight(v, "/")
	}
	if v := os.Getenv("LIVESUB_MAX_SESSIONS"); v != "" {
		n, err := strconv.Atoi(v)
		if err != nil || n < 1 {
			return fmt.Errorf("LIVESUB_MAX_SESSIONS 要是正整数：%q", v)
		}
		cfg.MaxSessions = n
	}
	if v := os.Getenv("LIVESUB_REALTIME_MODELS"); v != "" {
		cfg.RealtimeModels = setOf(strings.Split(v, ",")...)
	}
	if v := os.Getenv("LIVESUB_CHAT_MODELS"); v != "" {
		cfg.ChatModels = setOf(strings.Split(v, ",")...)
	}

	store, err := OpenStore(cfg.DBPath)
	if err != nil {
		return err
	}
	defer store.Close()
	srv := NewServer(cfg, store)
	httpServer := &http.Server{
		Addr:              cfg.Listen,
		Handler:           srv.Handler(),
		ReadHeaderTimeout: 10 * time.Second,
	}

	ctx, cancel := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer cancel()
	errc := make(chan error, 1)
	go func() {
		log.Printf("Livesub 服务器启动：%s → %s", cfg.Listen, cfg.UpstreamHTTP)
		errc <- httpServer.ListenAndServe()
	}()
	select {
	case err := <-errc:
		return err
	case <-ctx.Done():
	}
	log.Printf("正在关闭，结束 %d 路翻译…", srv.ActiveSessions())
	shutdownCtx, cancelShutdown := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancelShutdown()
	httpServer.Shutdown(shutdownCtx)
	srv.CloseAll(10 * time.Second)
	return nil
}

func cmdUser(args []string) error {
	if len(args) < 1 {
		return errors.New("缺少子命令：add / list / hours / renew / expire / disable / enable / token")
	}
	sub := args[0]
	fs := flag.NewFlagSet("user "+sub, flag.ExitOnError)
	db := fs.String("db", defaultDB(), "数据库文件")
	id := fs.Int64("id", 0, "账号编号")
	name := fs.String("name", "", "名字或备注")
	hours := fs.Float64("hours", 0, "时长（小时）")
	days := fs.Int("days", 0, "从现在起几天后到期，0 = 不过期")
	fs.Parse(args[1:])

	store, err := OpenStore(*db)
	if err != nil {
		return err
	}
	defer store.Close()
	needID := func() error {
		if *id <= 0 {
			return errors.New("请用 -id 指定账号编号（user list 可以看到）")
		}
		return nil
	}
	seconds := int64(*hours * 3600)

	switch sub {
	case "add":
		if *name == "" {
			return errors.New("请用 -name 填名字或备注")
		}
		newID, token, err := store.CreateUser(*name, seconds, expiryFromDays(*days))
		if err != nil {
			return err
		}
		fmt.Printf("已新建账号 %d（%s），时长 %s，%s\n令牌（只显示这一次，发给用户填进 App）：\n%s\n",
			newID, *name, fmtHours(seconds), fmtExpiry(expiryFromDays(*days)), token)
	case "list":
		users, err := store.ListUsers()
		if err != nil {
			return err
		}
		tw := tabwriter.NewWriter(os.Stdout, 0, 0, 2, ' ', 0)
		fmt.Fprintln(tw, "编号\t名字\t已用\t总时长\t剩余\t到期\t状态\t最近使用")
		for _, u := range users {
			status := "正常"
			switch {
			case u.Disabled:
				status = "已停用"
			case u.Expired(time.Now()):
				status = "已过期"
			case u.Remaining() <= 0:
				status = "时长用完"
			}
			fmt.Fprintf(tw, "%d\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n", u.ID, u.Name,
				fmtHours(u.UsedSeconds), fmtHours(u.QuotaSeconds), fmtHours(max(u.Remaining(), 0)),
				fmtExpiry(u.ExpiresAt), status, fmtTime(u.LastUsedAt))
		}
		tw.Flush()
	case "hours":
		if err := needID(); err != nil {
			return err
		}
		if err := store.AddQuota(*id, seconds); err != nil {
			return err
		}
		return printUser(store, *id)
	case "renew":
		if err := needID(); err != nil {
			return err
		}
		if err := store.ResetUsage(*id); err != nil {
			return err
		}
		if err := store.SetQuota(*id, seconds); err != nil {
			return err
		}
		if err := store.SetExpiry(*id, expiryFromDays(*days)); err != nil {
			return err
		}
		return printUser(store, *id)
	case "expire":
		if err := needID(); err != nil {
			return err
		}
		if err := store.SetExpiry(*id, expiryFromDays(*days)); err != nil {
			return err
		}
		return printUser(store, *id)
	case "disable", "enable":
		if err := needID(); err != nil {
			return err
		}
		if err := store.SetDisabled(*id, sub == "disable"); err != nil {
			return err
		}
		return printUser(store, *id)
	case "token":
		if err := needID(); err != nil {
			return err
		}
		token, err := store.ResetToken(*id)
		if err != nil {
			return err
		}
		fmt.Printf("账号 %d 的新令牌（旧令牌已失效）：\n%s\n", *id, token)
	default:
		return fmt.Errorf("不认识的子命令 %q", sub)
	}
	return nil
}

func cmdStats(args []string) error {
	fs := flag.NewFlagSet("stats", flag.ExitOnError)
	db := fs.String("db", defaultDB(), "数据库文件")
	days := fs.Int("days", 14, "统计最近几天")
	fs.Parse(args)
	store, err := OpenStore(*db)
	if err != nil {
		return err
	}
	defer store.Close()
	stats, err := store.Stats(*days)
	if err != nil {
		return err
	}
	tw := tabwriter.NewWriter(os.Stdout, 0, 0, 2, ' ', 0)
	fmt.Fprintln(tw, "日期\t翻译次数\t人数\t同传时长\t文字翻译请求")
	var total, chat int64
	for _, d := range stats {
		fmt.Fprintf(tw, "%s\t%d\t%d\t%s\t%d\n", d.Day, d.Sessions, d.Users, fmtHours(d.Seconds), d.ChatRequests)
		total += d.Seconds
		chat += d.ChatRequests
	}
	fmt.Fprintf(tw, "合计\t\t\t%s\t%d\n", fmtHours(total), chat)
	return tw.Flush()
}

func printUser(store *Store, id int64) error {
	u, err := store.UserByID(id)
	if err != nil {
		return err
	}
	state := ""
	if u.Disabled {
		state = "，已停用"
	}
	fmt.Printf("账号 %d（%s）：已用 %s / 总时长 %s，剩余 %s，%s%s\n", u.ID, u.Name,
		fmtHours(u.UsedSeconds), fmtHours(u.QuotaSeconds), fmtHours(max(u.Remaining(), 0)),
		fmtExpiry(u.ExpiresAt), state)
	return nil
}

func expiryFromDays(days int) int64 {
	if days <= 0 {
		return 0
	}
	return time.Now().AddDate(0, 0, days).Unix()
}

func fmtHours(seconds int64) string {
	return fmt.Sprintf("%.1f 小时", float64(seconds)/3600)
}

func fmtExpiry(ts int64) string {
	if ts == 0 {
		return "不过期"
	}
	return time.Unix(ts, 0).Format("2006-01-02 15:04") + " 到期"
}

func fmtTime(ts int64) string {
	if ts == 0 {
		return "-"
	}
	return time.Unix(ts, 0).Format("01-02 15:04")
}
