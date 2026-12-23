package scopes

import (
	"fmt"
	"slices"
	"strings"
)

type bundleParser func(bundle []byte) ([]Transition, error)

var bundleParsers = map[string]bundleParser{
	"goja": parseGoja,
}

var activeBundleParser = "goja"

func SetParser(name string) error {
	if _, ok := bundleParsers[name]; !ok {
		return fmt.Errorf("scopes: unknown bundle parser %q (available: %s)", name, strings.Join(AvailableParsers(), ", "))
	}
	activeBundleParser = name
	return nil
}

func ActiveParser() string {
	return activeBundleParser
}

func AvailableParsers() []string {
	names := make([]string, 0, len(bundleParsers))
	for name := range bundleParsers {
		names = append(names, name)
	}
	slices.Sort(names)
	return names
}

// Parse turns a parser's panic into an error: goja panics on escapes it cannot
// handle, and a bundle without function names must not cost the whole source map.
func Parse(bundle []byte) (transitions []Transition, err error) {
	defer func() {
		if r := recover(); r != nil {
			transitions, err = nil, fmt.Errorf("scopes: %s panicked: %v", activeBundleParser, r)
		}
	}()
	return bundleParsers[activeBundleParser](bundle)
}
