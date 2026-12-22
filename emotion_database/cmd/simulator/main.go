// Command simulator exercises the public API without a physical device or AI service.
package main

import (
	"bytes"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"flag"
	"fmt"
	"log"
	"net/http"
	"strings"
	"time"
)

var base = flag.String("url", "http://localhost:8080", "API base URL")
var client = http.Client{Timeout: 10 * time.Second}

func call(method, path, token string, input, output any) {
	var body bytes.Buffer
	if input != nil {
		if err := json.NewEncoder(&body).Encode(input); err != nil {
			log.Fatal(err)
		}
	}
	req, err := http.NewRequest(method, strings.TrimSuffix(*base, "/")+path, &body)
	if err != nil {
		log.Fatal(err)
	}
	req.Header.Set("Content-Type", "application/json")
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	resp, err := client.Do(req)
	if err != nil {
		log.Fatal(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode/100 != 2 {
		log.Fatalf("%s %s: %s", method, path, resp.Status)
	}
	if output != nil {
		if err := json.NewDecoder(resp.Body).Decode(output); err != nil {
			log.Fatal(err)
		}
	}
}

func main() {
	flag.Parse()
	var b [20]byte
	if _, err := rand.Read(b[:]); err != nil {
		log.Fatal(err)
	}
	username, password := "demo_"+hex.EncodeToString(b[:5]), hex.EncodeToString(b[5:])
	account := map[string]string{"username": username, "password": password}
	call("POST", "/user/register", "", account, nil)
	fmt.Printf("本次模拟账号 %s  密码 %s\n", username, password)
	var login struct{ Token string }
	call("POST", "/user/login", "", account, &login)
	var device struct {
		ID    uint   `json:"device_id"`
		Token string `json:"device_token"`
	}
	call("POST", "/api/devices", login.Token, map[string]string{"name": "Go simulator"}, &device)
	now := time.Now().In(time.FixedZone("CST", 8*3600))
	for i, sample := range []struct{ label, text, reply string }{
		{"sad", "最近复习有些累。", "想休息一会儿吗？"},
		{"neutral", "我想先把笔记整理好。", "可以从一小节开始。"},
		{"happy", "今天任务都完成了！", "今天辛苦啦！"},
	} {
		at := now.AddDate(0, 0, i-2)
		event := map[string]any{"event_id": fmt.Sprintf("sample-%d", i), "occurred_at": at, "text": sample.text, "emotion_label": sample.label, "suggestion": "[模拟] " + sample.reply}
		call("POST", "/api/emotion/upload", device.Token, event, nil)
		if i == 2 {
			var retry struct{ Duplicate bool }
			call("POST", "/api/emotion/upload", device.Token, event, &retry)
			if !retry.Duplicate {
				log.Fatal("重传未去重")
			}
		}
	}
	call("DELETE", fmt.Sprintf("/api/devices/%d", device.ID), login.Token, nil, nil)
	var rows []json.RawMessage
	call("GET", "/api/emotion/all", login.Token, nil, &rows)
	if len(rows) != 3 {
		log.Fatalf("预期 3 条记录，收到 %d", len(rows))
	}
	var stats struct{ Data map[string]any }
	call("GET", fmt.Sprintf("/api/emotions/dominant?filter=year&year=%d", now.Year()), login.Token, nil, &stats)
	if stats.Data[now.Format("2006-01")] == nil {
		log.Fatal("本月统计缺失")
	}
	fmt.Printf("模拟完成，3 条记录、1 次重传，设备已撤销。可登录看板查看 %s 的日志。\n", now.Format("2006-01-02"))
}
