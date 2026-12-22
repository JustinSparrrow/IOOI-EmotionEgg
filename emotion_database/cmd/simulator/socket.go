package main

import (
	"fmt"
	"log"
	"net/http"
	"strings"
	"time"

	"github.com/gorilla/websocket"
)

func demoSocket(jwt, token string, id uint, now time.Time) {
	connect := func() *websocket.Conn {
		addr := "ws" + strings.TrimPrefix(strings.TrimSuffix(*base, "/"), "http") + "/api/device/ws"
		c, _, err := websocket.DefaultDialer.Dial(addr, http.Header{"Authorization": []string{"Bearer " + token}})
		if err != nil {
			log.Fatal(err)
		}
		return c
	}
	exchange := func(c *websocket.Conn, event map[string]any) map[string]any {
		deadline := time.Now().Add(12 * time.Second)
		c.SetReadDeadline(deadline)
		c.SetWriteDeadline(deadline)
		if err := c.WriteJSON(event); err != nil {
			log.Fatal(err)
		}
		var msg struct {
			Type, Error string
			Data        map[string]any
		}
		if err := c.ReadJSON(&msg); err != nil {
			log.Fatal(err)
		}
		if msg.Type != "ack" {
			log.Fatal("设备请求失败 ", msg.Error)
		}
		return msg.Data
	}
	upload := map[string]any{"event_id": "replay", "type": "upload", "occurred_at": now.Add(-time.Minute), "text": "整理完笔记了", "emotion_label": "happy"}
	first := connect()
	saved := exchange(first, upload)
	first.Close()
	c := connect()
	defer c.Close()
	replay := exchange(c, upload)
	if replay["duplicate"] != true || saved["id"] != replay["id"] {
		log.Fatal("重复事件未正确去重")
	}
	fmt.Printf("设备 %d 已重连，重复上报复用了记录 %v\n", id, replay["id"])
	result := exchange(c, map[string]any{"event_id": "sample", "session_key": "demo", "type": "sample", "occurred_at": now,
		"sample": map[string]string{"transcript": "最近的情绪趋势怎么样？", "label": "neutral"}})
	fmt.Printf("模拟回复 #%v：%v\n", result["run_id"], result["reply"])
	var report struct{ Status string }
	call("GET", "/api/reports/"+now.Format(time.DateOnly), jwt, nil, &report)
	fmt.Println("日报状态", report.Status)
}
