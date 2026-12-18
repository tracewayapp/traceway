package shared

import "strings"

// LikeEscaper makes user text match literally inside a LIKE pattern whose escape character is \.
var LikeEscaper = strings.NewReplacer(`\`, `\\`, `%`, `\%`, `_`, `\_`)
