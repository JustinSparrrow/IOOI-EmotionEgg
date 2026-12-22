package database

import (
	"fmt"
	"log"

	"emotion_database/config"
	"emotion_database/model"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

// DB 全局数据库句柄。
// 这是当前的阶段性取舍：让 controller 可以直接使用。
// 后续引入 service 层时会改为依赖注入，去掉这个包级变量。
var DB *gorm.DB

// InitDB 连接数据库并执行自动迁移。
// 前置条件：调用方必须已执行 config.Load()，配置才有值。
func InitDB() {
	cfg := config.Get()

	// SQL 日志保留占位符，避免输出对话原文、密码哈希和设备凭证摘要。
	sqlLog := logger.New(log.Default(), logger.Config{LogLevel: logger.Error, ParameterizedQueries: true, IgnoreRecordNotFoundError: true})
	db, err := gorm.Open(postgres.Open(cfg.DB.DSN()), &gorm.Config{Logger: sqlLog})
	if err != nil {
		log.Fatal("数据库连接失败: ", err)
	}

	// 自动迁移：让表结构与 model 定义保持一致。
	// 注意 AutoMigrate 只做增量补齐，不会删除旧字段，
	// 因此它适合开发期快速迭代，不适合作为生产环境的版本化迁移方案。
	if err := Migrate(db); err != nil {
		log.Fatal("数据库迁移失败: ", err)
	}
	pool, err := db.DB()
	if err != nil {
		log.Fatal(err)
	}
	pool.SetMaxOpenConns(24)
	pool.SetMaxIdleConns(8)
	DB = db
	fmt.Printf("数据库已连接并完成迁移: %s@%s:%s/%s\n", cfg.DB.User, cfg.DB.Host, cfg.DB.Port, cfg.DB.Name)
}

func Migrate(db *gorm.DB) error {
	return db.AutoMigrate(
		&model.Device{}, &model.Session{}, &model.AgentRun{}, &model.Message{}, &model.ToolCall{}, &model.Memory{},
		&model.User{}, &model.DailyReport{},
		&model.EmotionInteraction{},
		&model.CommunityPost{},
		&model.Comment{},
	)
}
