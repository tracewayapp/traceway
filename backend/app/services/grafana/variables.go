package grafana

import (
	"encoding/json"
	"regexp"
	"strconv"
	"strings"
)

type selection struct {
	exact, pattern string
}

type dashboardVariables struct {
	sources map[string]string
	values  map[string]selection
}

func (d *grafanaDashboard) variables() dashboardVariables {
	v := dashboardVariables{map[string]string{}, map[string]selection{}}
	for _, input := range d.Inputs {
		if input.Type == "datasource" {
			v.sources[input.Name] = input.PluginID
		}
	}
	for _, variable := range d.Templating.List {
		if variable.Type == "datasource" {
			var plugin string
			if json.Unmarshal(variable.Query, &plugin) == nil {
				v.sources[variable.Name] = plugin
			}
			continue
		}
		var single string
		var values []string
		if json.Unmarshal(variable.Current.Value, &single) == nil {
			values = []string{single}
		} else if json.Unmarshal(variable.Current.Value, &values) != nil {
			continue
		}
		if variable.Name == "" || strings.HasPrefix(variable.Name, "__") || len(values) == 0 {
			continue
		}
		var selected selection
		if len(values) == 1 {
			selected.exact = strconv.Quote(values[0])
		}
		for i, s := range values {
			if s == "" || s == "$__all" || templateVariableRe.MatchString(s) {
				values = nil
				break
			}
			values[i] = regexp.QuoteMeta(s)
		}
		if len(values) > 0 {
			selected.pattern = strconv.Quote(strings.Join(values, "|"))
			v.values[variable.Name] = selected
		}
	}
	return v
}

var variableName = regexp.MustCompile(`^(?:\$(\w+)|\$\{(\w+)(?::regex)?\}|\[\[(\w+)(?::regex)?\]\])$`)

func referenceName(ref string) string {
	match := variableName.FindStringSubmatch(ref)
	if match == nil {
		return ""
	}
	return strings.Join(match[1:], "")
}

// Only bind whole matcher operands. Formatting arbitrary query text would
// also change template code, regex captures and Grafana's built-in macros.
func (v dashboardVariables) bindMatcher(m string) (string, bool) {
	i := strings.IndexAny(m, "\"`'")
	if i <= 0 || quotedEnd(m, i) != len(m) || m[len(m)-1] != m[i] || len(m)-i < 3 {
		return "", false
	}
	selected, ok := v.values[referenceName(m[i+1:len(m)-1])]
	if !ok {
		return "", false
	}
	prefix := strings.TrimSpace(m[:i])
	if strings.HasSuffix(prefix, "=~") || strings.HasSuffix(prefix, "!~") {
		return prefix + selected.pattern, true
	}
	if selected.exact != "" && strings.HasSuffix(prefix, "=") {
		return prefix + selected.exact, true
	}
	return "", false
}
