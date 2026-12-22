package controller

import (
	"net/http"
	"time"

	"emotion_database/database"
	"emotion_database/model"

	"github.com/gin-gonic/gin"
)

// CreateCommunityPost POST /community/post
func CreateCommunityPost(c *gin.Context) {
	userID := c.GetUint("user_id")

	var input struct {
		Content string `json:"content" binding:"required"`
	}
	if err := c.ShouldBindJSON(&input); err != nil {
		c.JSON(http.StatusBadRequest, gin.H{"error": err.Error()})
		return
	}

	post := model.CommunityPost{
		UserID:    userID,
		Content:   input.Content,
		Likes:     0,
		CreatedAt: time.Now(),
	}
	if err := database.DB.WithContext(c.Request.Context()).Create(&post).Error; err != nil {
		c.JSON(http.StatusInternalServerError, gin.H{"error": "Failed to create post"})
		return
	}

	c.JSON(http.StatusOK, gin.H{"message": "Post created"})
}

// GetCommunityPosts GET /community/posts
func GetCommunityPosts(c *gin.Context) {
	var posts []model.CommunityPost
	if err := database.DB.WithContext(c.Request.Context()).Preload("Comments").Find(&posts).Error; err != nil {
		c.JSON(http.StatusInternalServerError, gin.H{"error": "Failed to load posts"})
		return
	}

	c.JSON(http.StatusOK, gin.H{"data": posts})
}
