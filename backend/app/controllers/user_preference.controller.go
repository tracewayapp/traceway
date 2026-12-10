package controllers

import (
	"encoding/json"
	"net/http"
	"slices"
	"strings"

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

const languagePreferenceKey = "language"

// languagePreference holds the dashboard's language. An empty locale means the
// browser's own language, which is also what a user who never chose one gets.
type languagePreference struct {
	Locale string `json:"locale"`
}

// supportedLocales mirrors the locales of frontend/project.inlang/settings.json.
var supportedLocales = []string{"en", "zh-CN"}

func validLocale(locale string) bool {
	return locale == "" || slices.Contains(supportedLocales, locale)
}

func storedLanguagePreference(raw string) languagePreference {
	var pref languagePreference
	if err := json.Unmarshal([]byte(raw), &pref); err != nil || !validLocale(pref.Locale) {
		return languagePreference{}
	}
	return pref
}

func (userPreferenceController) Get(c *gin.Context) {
	userId := middleware.GetUserId(c)
	if userId == 0 {
		c.AbortWithStatus(http.StatusUnauthorized)
		return
	}
	tx := db.GetTx(c)
	stored, err := transactional.UserPreferenceRepository.Find(tx, userId, spanViewerPreferenceKey)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("failed to load user preference: %w", err))
		return
	}
	spanViewer := defaultSpanViewerPreference()
	if stored != nil {
		spanViewer = storedSpanViewerPreference(stored.Value)
	}
	stored, err = transactional.UserPreferenceRepository.Find(tx, userId, languagePreferenceKey)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("failed to load user preference: %w", err))
		return
	}
	language := languagePreference{}
	if stored != nil {
		language = storedLanguagePreference(stored.Value)
	}
	c.JSON(http.StatusOK, gin.H{"spanViewer": spanViewer, "language": language})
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

func (userPreferenceController) PutLanguage(c *gin.Context) {
	userId := middleware.GetUserId(c)
	if userId == 0 {
		c.AbortWithStatus(http.StatusUnauthorized)
		return
	}
	var pref languagePreference
	if err := c.ShouldBindJSON(&pref); err != nil {
		middleware.RejectBindError(c, err, "Invalid request body")
		return
	}
	if !validLocale(pref.Locale) {
		c.JSON(http.StatusUnprocessableEntity, gin.H{"error": "locale must be empty (browser default) or one of " + strings.Join(supportedLocales, ", ")})
		return
	}
	value, err := json.Marshal(pref)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("failed to encode user preference: %w", err))
		return
	}
	if err := transactional.UserPreferenceRepository.Upsert(db.GetTx(c), userId, languagePreferenceKey, string(value), ruleTimestamp()); err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("failed to save user preference: %w", err))
		return
	}
	c.JSON(http.StatusOK, pref)
}
