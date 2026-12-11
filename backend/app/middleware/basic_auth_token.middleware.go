package middleware

import "github.com/gin-gonic/gin"

// BasicAuthToken lets a client that only offers HTTP basic auth sign in with a
// Traceway token as the password, which is how Grafana's Prometheus and Loki data
// sources and most scrapers authenticate. The user name is ignored.
// It runs before UseAppAuth, which then sees the token as a bearer.
func BasicAuthToken(c *gin.Context) {
	if _, password, ok := c.Request.BasicAuth(); ok && password != "" {
		c.Request.Header.Set("Authorization", "Bearer "+password)
	}
	c.Next()
}
