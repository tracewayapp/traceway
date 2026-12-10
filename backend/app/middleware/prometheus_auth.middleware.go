package middleware

import "github.com/gin-gonic/gin"

// PrometheusBasicAuth lets a Prometheus client that only offers HTTP basic auth
// sign in with a Traceway token as the password, which is how Grafana's
// Prometheus data source and most scrapers authenticate. The user name is ignored.
// It runs before UseAppAuth, which then sees the token as a bearer.
func PrometheusBasicAuth(c *gin.Context) {
	if _, password, ok := c.Request.BasicAuth(); ok && password != "" {
		c.Request.Header.Set("Authorization", "Bearer "+password)
	}
	c.Next()
}
