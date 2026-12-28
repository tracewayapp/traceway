// Package memlimit reports how much memory this process may use. The embedded
// telemetry stores size their caches from it when the operator has not set them.
package memlimit

import (
	"fmt"
	"math"
	"os"
	"path"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
)

// Memory is what the process may use. The zero value means it could not be read,
// which is the case outside Linux.
type Memory struct {
	Bytes int64
	// Limited is set when a cgroup allows less than the host has: a container's
	// memory limit, or MemoryMax on a systemd unit.
	Limited bool
}

// Detect reads the limit once, since the stores ask for it more than once.
var Detect = sync.OnceValue(func() Memory { return detect("/") })

// MB rounds down.
func (m Memory) MB() int64 { return m.Bytes / (1024 * 1024) }

func (m Memory) String() string {
	switch {
	case m.Bytes == 0:
		return "an unknown amount of memory"
	case m.Limited:
		return fmt.Sprintf("a cgroup memory limit of %d MB", m.MB())
	default:
		return fmt.Sprintf("%d MB of host memory", m.MB())
	}
}

func detect(root string) Memory {
	host := hostMemory(root)
	limit := cgroupLimit(root)
	if limit > 0 && (host == 0 || limit < host) {
		return Memory{Bytes: limit, Limited: true}
	}
	return Memory{Bytes: host}
}

func hostMemory(root string) int64 {
	data, err := os.ReadFile(filepath.Join(root, "proc/meminfo"))
	if err != nil {
		return 0
	}
	for line := range strings.Lines(string(data)) {
		fields := strings.Fields(line)
		if len(fields) == 3 && fields[0] == "MemTotal:" && fields[2] == "kB" {
			kb, err := strconv.ParseInt(fields[1], 10, 64)
			if err != nil || kb <= 0 || kb > math.MaxInt64/1024 {
				return 0
			}
			return kb * 1024
		}
	}
	return 0
}

// cgroupLimit is the lowest limit on the way from the process's cgroup up to the
// root of the mount, 0 when there is none: a limit on a parent, such as a systemd
// slice, binds as well. In a container the path can be the host's, which does not
// exist in there. The container's own limit then sits at the root of the mount, so
// the root is always read and missing files are skipped.
func cgroupLimit(root string) int64 {
	unified, memory := "/", "/"
	data, _ := os.ReadFile(filepath.Join(root, "proc/self/cgroup"))
	for line := range strings.Lines(string(data)) {
		parts := strings.SplitN(strings.TrimSpace(line), ":", 3)
		if len(parts) != 3 {
			continue
		}
		if parts[0] == "0" && parts[1] == "" {
			unified = parts[2]
			continue
		}
		for controller := range strings.SplitSeq(parts[1], ",") {
			if controller == "memory" {
				memory = parts[2]
			}
		}
	}

	mount := filepath.Join(root, "sys/fs/cgroup")
	v2 := lowestLimit(mount, unified, "memory.max")
	v1 := lowestLimit(filepath.Join(mount, "memory"), memory, "memory.limit_in_bytes")
	if v2 == 0 || (v1 > 0 && v1 < v2) {
		return v1
	}
	return v2
}

func lowestLimit(mount, cgroup, file string) int64 {
	var lowest int64
	for dir := path.Clean("/" + cgroup); ; dir = path.Dir(dir) {
		if limit := readLimit(filepath.Join(mount, dir, file)); limit > 0 && (lowest == 0 || limit < lowest) {
			lowest = limit
		}
		if dir == "/" {
			return lowest
		}
	}
}

// readLimit returns 0 for no limit. cgroup v2 writes "max" for that, and v1 the
// largest number of whole pages an int64 holds.
func readLimit(file string) int64 {
	data, err := os.ReadFile(file)
	if err != nil {
		return 0
	}
	limit, err := strconv.ParseInt(strings.TrimSpace(string(data)), 10, 64)
	if err != nil || limit <= 0 || limit >= math.MaxInt64-(1<<20) {
		return 0
	}
	return limit
}
