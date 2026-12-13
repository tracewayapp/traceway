package tracequery

import (
	"errors"
	"strconv"
	"strings"
	"time"
)

// FromTagSearch writes the query of Tempo's tag search, the search before
// TraceQL: logfmt pairs that each name an attribute of a span or its resource,
// and duration bounds.
func FromTagSearch(tags string, minDuration, maxDuration time.Duration) (string, error) {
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
			if _, ok := staticKeywords[value]; !ok {
				return "", errors.New("invalid " + pair[0] + " " + strconv.Quote(pair[1]))
			}
		}
		conditions = append(conditions, a+" = "+value)
	}
	if minDuration > 0 {
		conditions = append(conditions, "duration >= "+minDuration.String())
	}
	if maxDuration > 0 {
		conditions = append(conditions, "duration <= "+maxDuration.String())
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
