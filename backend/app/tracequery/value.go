package tracequery

import (
	"encoding/base64"
	"encoding/json"
	"math"
	"strconv"
	"strings"
	"time"

	"github.com/prometheus/prometheus/model/labels"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
	commonpb "go.opentelemetry.io/proto/otlp/common/v1"
)

type Kind uint8

const (
	KindNil Kind = iota
	KindString
	KindInt
	KindFloat
	KindBool
	KindDuration
	KindStatus
	KindSpanKind
	KindArray
)

// Value is a typed TraceQL value. Int, Duration (nanoseconds), Status and
// SpanKind are held in I, Float in F.
type Value struct {
	K   Kind
	S   string
	I   int64
	F   float64
	B   bool
	Arr []Value
}

var nilValue = Value{}

func String(s string) Value          { return Value{K: KindString, S: s} }
func Int(i int64) Value              { return Value{K: KindInt, I: i} }
func Float(f float64) Value          { return Value{K: KindFloat, F: f} }
func Bool(b bool) Value              { return Value{K: KindBool, B: b} }
func Duration(d time.Duration) Value { return Value{K: KindDuration, I: int64(d)} }

var statusNames = []string{"unset", "ok", "error"}

var kindNames = []string{"unspecified", "internal", "server", "client", "producer", "consumer"}

func (v Value) IsNil() bool { return v.K == KindNil }

func (v Value) numeric() bool { return v.K == KindInt || v.K == KindFloat || v.K == KindDuration }

func (v Value) float() float64 {
	if v.K == KindFloat {
		return v.F
	}
	return float64(v.I)
}

// Number is the value as a sample: a duration in seconds, as Tempo reports it.
func (v Value) Number() (float64, bool) {
	switch v.K {
	case KindInt:
		return float64(v.I), true
	case KindFloat:
		return v.F, true
	case KindDuration:
		return time.Duration(v.I).Seconds(), true
	}
	return 0, false
}

// Text is the value as a label value or a tag value.
func (v Value) Text() string {
	switch v.K {
	case KindString:
		return v.S
	case KindInt:
		return strconv.FormatInt(v.I, 10)
	case KindFloat:
		return strconv.FormatFloat(v.F, 'g', -1, 64)
	case KindBool:
		return strconv.FormatBool(v.B)
	case KindDuration:
		return time.Duration(v.I).String()
	case KindStatus:
		if v.I >= 0 && int(v.I) < len(statusNames) {
			return statusNames[v.I]
		}
	case KindSpanKind:
		if v.I >= 0 && int(v.I) < len(kindNames) {
			return kindNames[v.I]
		}
	case KindArray:
		text, _ := json.Marshal(v.json())
		return string(text)
	case KindNil:
		return "nil"
	}
	return strconv.FormatInt(v.I, 10)
}

func (v Value) json() any {
	switch v.K {
	case KindNil:
		return nil
	case KindArray:
		items := make([]any, len(v.Arr))
		for i, item := range v.Arr {
			items[i] = item.json()
		}
		return items
	case KindString:
		return v.S
	case KindInt:
		return v.I
	case KindFloat:
		if math.IsNaN(v.F) || math.IsInf(v.F, 0) {
			return v.Text()
		}
		return v.F
	case KindBool:
		return v.B
	}
	return v.Text()
}

// TypeName is the type Tempo's tag values API names.
func (v Value) TypeName() string {
	switch v.K {
	case KindInt:
		return "int"
	case KindFloat:
		return "float"
	case KindBool:
		return "bool"
	case KindDuration:
		return "duration"
	case KindStatus, KindSpanKind:
		return "keyword"
	}
	return "string"
}

// key identifies the value within its type, for grouping.
func (v Value) key() string {
	prefix := string(rune('a' + v.K))
	if v.K != KindArray {
		return prefix + v.Text()
	}
	var b strings.Builder
	b.WriteString(prefix)
	for _, item := range v.Arr {
		key := item.key()
		b.WriteString(strconv.Itoa(len(key)))
		b.WriteByte(':')
		b.WriteString(key)
	}
	return b.String()
}

func fromAnyValue(value *commonpb.AnyValue) Value {
	if value == nil {
		return nilValue
	}
	switch v := value.Value.(type) {
	case *commonpb.AnyValue_StringValue:
		return String(v.StringValue)
	case *commonpb.AnyValue_IntValue:
		return Int(v.IntValue)
	case *commonpb.AnyValue_DoubleValue:
		return Float(v.DoubleValue)
	case *commonpb.AnyValue_BoolValue:
		return Bool(v.BoolValue)
	case *commonpb.AnyValue_BytesValue:
		return String(base64.StdEncoding.EncodeToString(v.BytesValue))
	case *commonpb.AnyValue_ArrayValue:
		items := make([]Value, 0, len(v.ArrayValue.GetValues()))
		for _, item := range v.ArrayValue.GetValues() {
			items = append(items, fromAnyValue(item))
		}
		return Value{K: KindArray, Arr: items}
	case *commonpb.AnyValue_KvlistValue:
		text, _ := json.Marshal(shared.JSONAttributes(v.KvlistValue.GetValues()))
		return String(string(text))
	}
	return nilValue
}

// AnyValue is the value as OTLP JSON writes it, for Tempo's responses.
func (v Value) AnyValue() map[string]any {
	switch v.K {
	case KindString:
		return map[string]any{"stringValue": v.S}
	case KindInt:
		return map[string]any{"intValue": strconv.FormatInt(v.I, 10)}
	case KindFloat:
		switch {
		case math.IsNaN(v.F):
			return map[string]any{"doubleValue": "NaN"}
		case math.IsInf(v.F, 1):
			return map[string]any{"doubleValue": "Infinity"}
		case math.IsInf(v.F, -1):
			return map[string]any{"doubleValue": "-Infinity"}
		}
		return map[string]any{"doubleValue": v.F}
	case KindBool:
		return map[string]any{"boolValue": v.B}
	case KindArray:
		items := make([]map[string]any, len(v.Arr))
		for i, item := range v.Arr {
			items[i] = item.AnyValue()
		}
		return map[string]any{"arrayValue": map[string]any{"values": items}}
	case KindNil:
		return map[string]any{}
	}
	return map[string]any{"stringValue": v.Text()}
}

// Proto is the value as an OTLP AnyValue, which Tempo's protobuf answers use;
// a missing value is an empty AnyValue.
func (v Value) Proto() *commonpb.AnyValue {
	switch v.K {
	case KindNil:
		return &commonpb.AnyValue{}
	case KindString:
		return &commonpb.AnyValue{Value: &commonpb.AnyValue_StringValue{StringValue: v.S}}
	case KindInt:
		return &commonpb.AnyValue{Value: &commonpb.AnyValue_IntValue{IntValue: v.I}}
	case KindFloat:
		return &commonpb.AnyValue{Value: &commonpb.AnyValue_DoubleValue{DoubleValue: v.F}}
	case KindBool:
		return &commonpb.AnyValue{Value: &commonpb.AnyValue_BoolValue{BoolValue: v.B}}
	case KindArray:
		items := make([]*commonpb.AnyValue, len(v.Arr))
		for i, item := range v.Arr {
			items[i] = item.Proto()
		}
		return &commonpb.AnyValue{Value: &commonpb.AnyValue_ArrayValue{ArrayValue: &commonpb.ArrayValue{Values: items}}}
	}
	return &commonpb.AnyValue{Value: &commonpb.AnyValue_StringValue{StringValue: v.Text()}}
}

// compare applies a comparison operator. A missing value matches nothing, an
// array matches when one of its elements does (!= and !~ when none of them is
// equal or matches), and values of unrelated types never match.
func compare(op string, l, r Value, re *labels.FastRegexMatcher) bool {
	if l.IsNil() || r.IsNil() {
		return false
	}
	if l.K == KindArray {
		negated := op == "!=" || op == "!~"
		positive := op
		switch op {
		case "!=":
			positive = "="
		case "!~":
			positive = "=~"
		}
		for _, item := range l.Arr {
			if compare(positive, item, r, re) {
				return !negated
			}
		}
		return negated
	}
	switch op {
	case "=~", "!~":
		if l.K != KindString || re == nil {
			return false
		}
		return re.MatchString(l.S) == (op == "=~")
	}
	var c int
	switch {
	case l.numeric() && r.numeric():
		switch {
		case l.K == KindFloat && math.IsNaN(l.F), r.K == KindFloat && math.IsNaN(r.F):
			return op == "!="
		case l.K == KindFloat && r.K == KindFloat:
			c = cmpFloat(l.F, r.F)
		case l.K == KindFloat:
			c = -cmpIntFloat(r.I, l.F)
		case r.K == KindFloat:
			c = cmpIntFloat(l.I, r.F)
		default:
			c = cmpInt(l.I, r.I)
		}
	case l.K != r.K:
		return false
	case l.K == KindString:
		c = cmpString(l.S, r.S)
	case l.K == KindBool, l.K == KindStatus, l.K == KindSpanKind:
		if op != "=" && op != "!=" {
			return false
		}
		if (l.K == KindBool && l.B == r.B) || (l.K != KindBool && l.I == r.I) {
			c = 0
		} else {
			c = 1
		}
	default:
		return false
	}
	switch op {
	case "=":
		return c == 0
	case "!=":
		return c != 0
	case "<":
		return c < 0
	case "<=":
		return c <= 0
	case ">":
		return c > 0
	case ">=":
		return c >= 0
	}
	return false
}

func cmpIntFloat(i int64, f float64) int {
	if f >= 1<<63 {
		return -1
	}
	if f < -1<<63 {
		return 1
	}
	if cmp := cmpInt(i, int64(f)); cmp != 0 {
		return cmp
	}
	// Only the fractional part can differ now.
	return cmpFloat(float64(i), f)
}

func cmpInt(a, b int64) int {
	switch {
	case a < b:
		return -1
	case a > b:
		return 1
	}
	return 0
}

func cmpFloat(a, b float64) int {
	switch {
	case a < b:
		return -1
	case a > b:
		return 1
	}
	return 0
}

func cmpString(a, b string) int {
	switch {
	case a < b:
		return -1
	case a > b:
		return 1
	}
	return 0
}

// arithmetic applies + - * / % ^ to numbers. Two integers stay an integer except
// in a division and a power; a duration stays a duration when added to or
// subtracted from one, or scaled by a number.
func arithmetic(op string, l, r Value) Value {
	if !l.numeric() || !r.numeric() {
		return nilValue
	}
	if l.K == KindInt && r.K == KindInt {
		switch op {
		case "+":
			return Int(l.I + r.I)
		case "-":
			return Int(l.I - r.I)
		case "*":
			return Int(l.I * r.I)
		case "%":
			if r.I == 0 {
				return nilValue
			}
			return Int(l.I % r.I)
		}
	}
	lf, rf := l.float(), r.float()
	var f float64
	switch op {
	case "+":
		f = lf + rf
	case "-":
		f = lf - rf
	case "*":
		f = lf * rf
	case "/":
		f = lf / rf
	case "%":
		f = math.Mod(lf, rf)
	case "^":
		f = math.Pow(lf, rf)
	}
	durationResult := false
	switch op {
	case "+", "-":
		durationResult = l.K == KindDuration || r.K == KindDuration
	case "*":
		durationResult = (l.K == KindDuration) != (r.K == KindDuration)
	case "/":
		durationResult = l.K == KindDuration && r.K != KindDuration
	}
	if durationResult && !math.IsNaN(f) && math.Abs(f) < math.MaxInt64 {
		return Duration(time.Duration(f))
	}
	return Float(f)
}
