// Built-in field operators use bound parameters for all user-supplied values.
package shared

type FieldOperator string

func (op FieldOperator) Valid(hasValue, allowContains bool) bool {
	switch op {
	case "":
		return true
	case "=", "!=":
		return hasValue
	case "~=", "!~=":
		return hasValue && allowContains
	default:
		return false
	}
}

func (op FieldOperator) Compare(equality, substring string) string {
	switch op {
	case "", "=":
		return equality
	case "!=":
		return "NOT (" + equality + ")"
	case "~=", "!~=":
		if substring != "" {
			if op == "~=" {
				return substring
			}
			return "NOT (" + substring + ")"
		}
	}
	return "1 = 0"
}

// SQLite and DuckDB use named parameters. ClickHouse uses positional parameters.
func (op FieldOperator) LogText(column, param string) string {
	contains := "INSTR(LOWER(" + column + "), LOWER(" + param + ")) > 0"
	if param == "?" {
		contains = "positionCaseInsensitiveUTF8(" + column + ", ?) > 0"
	}
	return op.Compare(column+" = "+param, contains)
}

const MaxFieldFilters = 20

// FieldFilter is one more condition on a built-in field. A search has one
// parameter per field; every further condition on the same field comes as one
// of these, and all of them must hold.
type FieldFilter struct {
	Field string        `json:"field"`
	Op    FieldOperator `json:"op"`
	Value string        `json:"value"`
}

// Selects is true when the filter names the rows to keep, not the ones to drop.
func (f FieldFilter) Selects() bool {
	return f.Op == "" || f.Op == "="
}

var logFilterColumns = map[string]string{
	"serviceName": "service_name", "scopeName": "scope_name", "traceId": "trace_id", "spanId": "span_id", "body": "body",
}

func (f FieldFilter) takesSubstring() bool {
	return f.Field == "serviceName" || f.Field == "scopeName"
}

func (f FieldFilter) ValidForLogs() bool {
	return logFilterColumns[f.Field] != "" && f.Op.Valid(f.Value != "", f.takesSubstring()) && f.Value != ""
}

// LogCondition compares the field with param, a placeholder for the value. It
// is "" for a field that logs do not have.
func (f FieldFilter) LogCondition(param string) string {
	column := logFilterColumns[f.Field]
	switch {
	case column == "":
		return ""
	case f.takesSubstring():
		return f.Op.LogText(column, param)
	default:
		return f.Op.Compare(column+" = "+param, "")
	}
}
