// Операторы обычных полей. Пользовательский ввод в SQL попадает только через параметры.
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

// SQLite и DuckDB используют именованные параметры, ClickHouse — позиционные.
func (op FieldOperator) LogText(column, param string) string {
	contains := "INSTR(LOWER(" + column + "), LOWER(" + param + ")) > 0"
	if param == "?" {
		contains = "positionCaseInsensitive(" + column + ", ?) > 0"
	}
	return op.Compare(column+" = "+param, contains)
}
