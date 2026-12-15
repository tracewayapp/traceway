package tracequery

import (
	"errors"
	"regexp"
	"strconv"
	"strings"
	"time"
)

// FromTagSearch writes the query of Tempo's tag search, the search before
// TraceQL: logfmt pairs that each name an attribute of a span or its resource,
// and duration bounds.
func FromTagSearch(tags string, minDuration, maxDuration time.Duration) (string, error) {
	if len(tags) > MaxQueryLength {
		return "", errors.New("tags exceed the query length limit")
	}
	pairs, err := parseLogfmt(tags)
	if err != nil {
		return "", err
	}
	var conditions []string
	for _, pair := range pairs {
		a := "." + strconv.Quote(pair[0])
		switch pair[0] {
		case "name", "status", "kind":
			a = pair[0]
		}
		value := strconv.Quote(pair[1])
		if pair[0] == "status" || pair[0] == "kind" {
			value = pair[1]
			if kind := staticKeywords[value].K; pair[0] == "status" && kind != KindStatus || pair[0] == "kind" && kind != KindSpanKind {
				return "", errors.New("invalid " + pair[0] + " " + strconv.Quote(pair[1]))
			}
			conditions = append(conditions, a+" = "+value)
			continue
		}
		if pair[0] == "http.status_code" {
			if n, err := strconv.ParseInt(pair[1], 10, 64); err == nil {
				// Legacy tags carry no type. Native spans store strings, while
				// OpenTelemetry commonly sends the status code as an integer.
				conditions = append(conditions, "("+a+" = "+strconv.FormatInt(n, 10)+" || "+a+" = "+value+")")
				continue
			}
		}
		pattern := "(?is).*" + regexp.QuoteMeta(pair[1]) + ".*"
		conditions = append(conditions, a+" =~ "+strconv.Quote(pattern))
	}
	if minDuration > 0 {
		conditions = append(conditions, "trace:duration >= "+minDuration.String())
	}
	if maxDuration > 0 {
		conditions = append(conditions, "trace:duration <= "+maxDuration.String())
	}
	return "{ " + strings.Join(conditions, " && ") + " }", nil
}

func parseLogfmt(s string) ([][2]string, error) {
	var pairs [][2]string
	i := 0
	for {
		for i < len(s) && s[i] == ' ' {
			i++
		}
		if i >= len(s) {
			return pairs, nil
		}
		start := i
		for i < len(s) && s[i] != '=' && s[i] != ' ' {
			i++
		}
		key := s[start:i]
		if key == "" || i >= len(s) || s[i] != '=' {
			return nil, errors.New("invalid tags: expected key=value pairs")
		}
		i++
		var value string
		if i < len(s) && s[i] == '"' {
			v, n, err := lexString(s[i:])
			if err != nil {
				return nil, errors.New("invalid tags: " + err.Error())
			}
			value, i = v, i+n
		} else {
			start = i
			for i < len(s) && s[i] != ' ' {
				i++
			}
			value = s[start:i]
		}
		pairs = append(pairs, [2]string{key, value})
	}
}
