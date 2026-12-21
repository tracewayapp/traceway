package companion

import (
	"testing"

	"github.com/tracewayapp/traceway/backend/v2/app/config"
)

// The Rust backend derives the same value (backend-rust/src/companion.rs has this test too).
func TestSecretMatchesTheServer(t *testing.T) {
	before := config.Config
	t.Cleanup(func() { config.Config = before })
	config.Config = &config.Cfg{JWTSecret: "a secret of the companion tests, long enough"}
	if got := Secret(); got != "551d2641c47a6be0e582a80a1b2e768e5404bf290e9e2d74c5fcea76f5b5241c" {
		t.Errorf("Secret() = %s", got)
	}
}
