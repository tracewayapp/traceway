package controllers

import (
	"encoding/json"
	"net/http"

	"github.com/gin-gonic/gin"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
)

type userPreferenceController struct{}

var UserPreferenceController = userPreferenceController{}

const spanViewerPreferenceKey = "span_viewer"

type spanViewerPreference struct {
	Layout    string `json:"layout"`
	SelfTime  bool   `json:"selfTime"`
	Breakdown bool   `json:"breakdown"`
	ParentBox bool   `json:"parentBox"`
}

func defaultSpanViewerPreference() spanViewerPreference {
	return spanViewerPreference{Layout: "tree"}
}

func validSpanViewerLayout(layout string) bool {
	return layout == "tree" || layout == "flame"
}

// storedSpanViewerPreference answers the defaults for a value this version cannot
// read, so a row written by another version never breaks the span viewer.
func storedSpanViewerPreference(raw string) spanViewerPreference {
	var pref spanViewerPreference
	if err := json.Unmarshal([]byte(raw), &pref); err != nil || !validSpanViewerLayout(pref.Layout) {
		return defaultSpanViewerPreference()
	}
	return pref
}

func (userPreferenceController) Get(c *gin.Context) {
	userId := middleware.GetUserId(c)
	if userId == 0 {
		c.AbortWithStatus(http.StatusUnauthorized)
		return
	}
	stored, err := transactional.UserPreferenceRepository.Find(db.GetTx(c), userId, spanViewerPreferenceKey)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("failed to load user preference: %w", err))
		return
	}
	spanViewer := defaultSpanViewerPreference()
	if stored != nil {
		spanViewer = storedSpanViewerPreference(stored.Value)
	}
	c.JSON(http.StatusOK, gin.H{"spanViewer": spanViewer})
}

func (userPreferenceController) PutSpanViewer(c *gin.Context) {
	userId := middleware.GetUserId(c)
	if userId == 0 {
		c.AbortWithStatus(http.StatusUnauthorized)
		return
	}
	var pref spanViewerPreference
	if err := c.ShouldBindJSON(&pref); err != nil {
		middleware.RejectBindError(c, err, "Invalid request body")
		return
	}
	if !validSpanViewerLayout(pref.Layout) {
		c.JSON(http.StatusUnprocessableEntity, gin.H{"error": "layout must be tree or flame"})
		return
	}
	value, err := json.Marshal(pref)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("failed to encode user preference: %w", err))
		return
	}
	if err := transactional.UserPreferenceRepository.Upsert(db.GetTx(c), userId, spanViewerPreferenceKey, string(value), ruleTimestamp()); err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("failed to save user preference: %w", err))
		return
	}
	c.JSON(http.StatusOK, pref)
}
