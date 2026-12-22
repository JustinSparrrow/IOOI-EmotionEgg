package router_test

import (
	"context"
	"errors"
	"reflect"
	"testing"
	"time"

	"emotion_database/agent"
	"emotion_database/database"
	"emotion_database/model"
	"emotion_database/repository"
)

type brokenEmbedding struct{}

func (brokenEmbedding) Space() string { return "unavailable" }
func (brokenEmbedding) Embed(context.Context, string) ([]float32, error) {
	return nil, errors.New("offline")
}

func TestSemanticMemory(t *testing.T) {
	testRouter(t, false)
	ctx := context.Background()
	db := database.DB
	user := model.User{Username: "tester", Password: "not-used"}
	if err := db.Create(&user).Error; err != nil {
		t.Fatal(err)
	}
	event := model.EmotionInteraction{UserID: user.ID}
	if err := db.Create(&event).Error; err != nil {
		t.Fatal(err)
	}
	r := repository.Reader{Store: repository.Store{DB: db, Embedder: agent.MockEmbedder{}}, Event: event}
	save := func(content string) model.Memory {
		m, err := r.Remember(ctx, user.ID, event.ID, content)
		if err != nil {
			t.Fatal(err)
		}
		return m
	}
	check := func(q string, want ...string) {
		t.Helper()
		got, err := r.Search(ctx, q)
		if err != nil || len(got) != len(want) || (len(want) > 0 && !reflect.DeepEqual(got, want)) {
			t.Fatal(q, got, want, err)
		}
	}
	old := save("数学考试")
	if old.Space == "" || len(old.Vector) == 0 {
		t.Fatal("embedding missing")
	}
	save("朋友和我去跑步")
	check("测验", "数学考试")
	check("睡眠")
	if err := db.Model(&old).Updates(map[string]any{"space": "legacy", "vector": nil}).Error; err != nil {
		t.Fatal(err)
	}
	check("测验", "数学考试")
	var repaired model.Memory
	if err := db.First(&repaired, old.ID).Error; err != nil || len(repaired.Vector) == 0 || repaired.Space != r.Embedder.Space() {
		t.Fatal("not repaired", err, repaired.Space, len(repaired.Vector))
	}
	save("明天考试")
	exact := save("数学测验")
	check("测验", "数学测验", "明天考试", "数学考试")
	if err := db.Model(&exact).Update("expires_at", time.Now().Add(-time.Hour)).Error; err != nil {
		t.Fatal(err)
	}
	check("测验", "明天考试", "数学考试")
	if err := r.PauseMemory(ctx, user.ID, true); err != nil {
		t.Fatal(err)
	}
	check("测验")
	if err := r.PauseMemory(ctx, user.ID, false); err != nil {
		t.Fatal(err)
	}
	r.Embedder = brokenEmbedding{}
	check("数学", "数学考试")
	check("测验")
	save("离线可保存")
	check("离线", "离线可保存")
}
