package tracequery

import (
	"github.com/prometheus/prometheus/model/labels"
)

type intrinsic int

const (
	notIntrinsic intrinsic = iota
	iName
	iStatus
	iStatusMessage
	iKind
	iDuration
	iSpanID
	iParentID
	iChildCount
	iTraceID
	iTraceDuration
	iRootName
	iRootService
	iEventName
	iEventTimeSinceStart
	iLinkTraceID
	iLinkSpanID
	iScopeName
	iScopeVersion
	iNestedSetLeft
	iNestedSetRight
	iNestedSetParent
)

// The intrinsics written without a scope, and those written scope:name.
var bareIntrinsics = map[string]intrinsic{
	"name":            iName,
	"status":          iStatus,
	"statusMessage":   iStatusMessage,
	"kind":            iKind,
	"duration":        iDuration,
	"childCount":      iChildCount,
	"rootName":        iRootName,
	"rootServiceName": iRootService,
	"traceDuration":   iTraceDuration,
	"nestedSetLeft":   iNestedSetLeft,
	"nestedSetRight":  iNestedSetRight,
	"nestedSetParent": iNestedSetParent,
}

var scopedIntrinsics = map[string]map[string]intrinsic{
	"span": {"name": iName, "status": iStatus, "statusMessage": iStatusMessage, "kind": iKind, "duration": iDuration,
		"id": iSpanID, "parentID": iParentID, "childCount": iChildCount},
	"trace":           {"id": iTraceID, "duration": iTraceDuration, "rootName": iRootName, "rootService": iRootService},
	"event":           {"name": iEventName, "timeSinceStart": iEventTimeSinceStart},
	"link":            {"traceID": iLinkTraceID, "spanID": iLinkSpanID},
	"instrumentation": {"name": iScopeName, "version": iScopeVersion},
}

// IntrinsicTags are the intrinsics Tempo's tags API lists.
var IntrinsicTags = []string{
	"duration", "event:name", "event:timeSinceStart", "instrumentation:name", "instrumentation:version", "kind",
	"link:spanID", "link:traceID", "name", "nestedSetLeft", "nestedSetParent", "nestedSetRight", "rootName", "rootServiceName",
	"span:childCount", "span:duration", "span:id", "span:kind", "span:name", "span:parentID", "span:status",
	"span:statusMessage", "status", "statusMessage",
	"trace:duration", "trace:id", "trace:rootName", "trace:rootService", "traceDuration",
}

// Attribute names a value of a span: an attribute in a scope ("span",
// "resource", "event", "link", "instrumentation", or "" for span then
// resource), or an intrinsic.
type Attribute struct {
	Scope     string
	Name      string
	Intrinsic intrinsic
	// Text is the attribute as the query wrote it.
	Text string
}

func (a Attribute) IsIntrinsic() bool { return a.Intrinsic != notIntrinsic }

// traceLevel reports whether the attribute is a property of the whole trace.
func (a Attribute) traceLevel() bool {
	switch a.Intrinsic {
	case iTraceDuration, iRootName, iRootService, iChildCount, iNestedSetLeft, iNestedSetRight, iNestedSetParent:
		return true
	}
	return false
}

func (a Attribute) event() bool {
	return a.Scope == "event" || a.Intrinsic == iEventName || a.Intrinsic == iEventTimeSinceStart
}

func (a Attribute) link() bool {
	return a.Scope == "link" || a.Intrinsic == iLinkTraceID || a.Intrinsic == iLinkSpanID
}

type expr interface{}

type binaryExpr struct {
	op   string
	l, r expr
	re   *labels.FastRegexMatcher
}

func (b *binaryExpr) attributeLiteral() (*attrExpr, *staticExpr, string) {
	left, right, op := b.l, b.r, b.op
	if _, ok := left.(*staticExpr); ok {
		left, right, op = right, left, mirror(op)
	}
	a, _ := left.(*attrExpr)
	v, _ := right.(*staticExpr)
	return a, v, op
}

type unaryExpr struct {
	op string
	e  expr
}

type staticExpr struct{ v Value }

type attrExpr struct{ a Attribute }

var reverseRelation = map[string]string{">": "<", "<": ">", ">>": "<<", "<<": ">>", "~": "~"}

func relationBase(op string) string {
	if op[0] == '!' || op[0] == '&' {
		return op[1:]
	}
	return op
}

type spansetExpr interface{}

// filterExpr is { cond }; a nil cond matches every span. events and links say
// whether cond reads an event's or a link's values, so that it is checked
// against each of the span's events or links.
type filterExpr struct {
	cond          expr
	events, links bool
}

type spansetOp struct {
	op   string
	l, r spansetExpr
}

type pipelineExpr struct{ p *Pipeline }

type stage interface{}

type spansetStage struct{ e spansetExpr }

type scalarFilter struct {
	op   string
	l, r expr
}

type aggregateExpr struct {
	fn string
	e  expr
}

type groupStage struct {
	e    expr
	text string
}

type selectStage struct{ attrs []Attribute }

type coalesceStage struct{}

// Pipeline is a spanset expression followed by the stages that act on its
// spansets.
type Pipeline struct {
	stages []stage
}

// MetricsAggregate turns the spans a pipeline selects into time series.
type MetricsAggregate struct {
	Fn        string
	Attr      *Attribute
	Quantiles []float64
	By        []Attribute
	// compare() splits the spans into those its filter selects, within its
	// window when it has one, and the rest, the baseline.
	Selection      *filterExpr
	TopN           int
	HasWindow      bool
	SelectionStart int64
	SelectionEnd   int64
}

type secondStage struct {
	fn string
	n  int
}

// Query is a parsed TraceQL query: a search, or a metrics query when Metrics is
// set.
type Query struct {
	Pipeline *Pipeline
	Metrics  *MetricsAggregate
	second   *secondStage
	filters  map[string]string
}
