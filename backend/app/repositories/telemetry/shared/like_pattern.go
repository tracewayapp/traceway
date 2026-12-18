package shared

import "strings"

var likeEscaper = strings.NewReplacer(`\`, `\\`, `%`, `\%`, `_`, `\_`)

// LikeSubstringPattern builds a LIKE or ILIKE pattern for a literal substring.
// SQLite and DuckDB require an explicit ESCAPE '\' for the backslash.
func LikeSubstringPattern(text string) string {
	return "%" + likeEscaper.Replace(text) + "%"
}
