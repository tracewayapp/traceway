package memlimit

import (
	"os"
	"path/filepath"
	"runtime"
	"testing"
)

const (
	mb = int64(1024 * 1024)

	meminfo16GB = "MemTotal:       16777216 kB\nMemFree:          812340 kB\n"
	noLimitV1   = "9223372036854771712\n"
)

func fakeRoot(t *testing.T, files map[string]string) string {
	t.Helper()
	root := t.TempDir()
	for name, content := range files {
		file := filepath.Join(root, name)
		if err := os.MkdirAll(filepath.Dir(file), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(file, []byte(content), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	return root
}

func TestDetect(t *testing.T) {
	tests := []struct {
		name  string
		files map[string]string
		want  Memory
	}{
		{
			name: "not Linux",
			want: Memory{},
		},
		{
			name: "host without a limit",
			files: map[string]string{
				"proc/meminfo":     meminfo16GB,
				"proc/self/cgroup": "0::/user.slice/session.scope\n",
				"sys/fs/cgroup/user.slice/session.scope/memory.max": "max\n",
				"sys/fs/cgroup/user.slice/memory.max":               "max\n",
			},
			want: Memory{Bytes: 16384 * mb},
		},
		{
			name: "container with its own cgroup namespace",
			files: map[string]string{
				"proc/meminfo":             meminfo16GB,
				"proc/self/cgroup":         "0::/\n",
				"sys/fs/cgroup/memory.max": "1073741824\n",
			},
			want: Memory{Bytes: 1024 * mb, Limited: true},
		},
		{
			name: "container in the host's cgroup namespace",
			files: map[string]string{
				"proc/meminfo":     meminfo16GB,
				"proc/self/cgroup": "0::/system.slice/docker-abc.scope\n",
				"sys/fs/cgroup/system.slice/docker-abc.scope/memory.max": "536870912\n",
			},
			want: Memory{Bytes: 512 * mb, Limited: true},
		},
		{
			name: "cgroup v2 subtree mounted at the conventional path",
			files: map[string]string{
				"proc/meminfo":                   meminfo16GB,
				"proc/self/cgroup":               "0::/sandbox/child\n",
				"proc/self/mountinfo":            "47 45 0:31 /sandbox /sys/fs/cgroup rw shared:7 - cgroup2 cgroup rw\n",
				"sys/fs/cgroup/memory.max":       "4294967296\n",
				"sys/fs/cgroup/child/memory.max": "536870912\n",
			},
			want: Memory{Bytes: 512 * mb, Limited: true},
		},
		{
			name: "v1 memory controller mounted elsewhere with a tighter parent limit",
			files: map[string]string{
				"proc/meminfo":                                   meminfo16GB,
				"proc/self/cgroup":                               "9:cpu,memory:/tenant/team/service\n",
				"proc/self/mountinfo":                            "31 20 0:21 /tenant /limits\\040here rw - cgroup cgroup rw,cpu,memory\n",
				"limits here/team/memory.limit_in_bytes":         "268435456\n",
				"limits here/team/service/memory.limit_in_bytes": "1073741824\n",
			},
			want: Memory{Bytes: 256 * mb, Limited: true},
		},
		{
			name: "ignore a mount of a sibling cgroup with the same prefix",
			files: map[string]string{
				"proc/meminfo":     meminfo16GB,
				"proc/self/cgroup": "0::/tenant2/service\n",
				"proc/self/mountinfo": "47 45 0:31 /tenant /other rw - cgroup2 cgroup rw\n" +
					"48 45 0:31 / /sys/fs/cgroup rw - cgroup2 cgroup rw\n",
				"other/memory.max":                 "268435456\n",
				"sys/fs/cgroup/tenant2/memory.max": "1073741824\n",
			},
			want: Memory{Bytes: 1024 * mb, Limited: true},
		},
		{
			name: "a mount of a different subtree is never the process root",
			files: map[string]string{
				"proc/meminfo":             meminfo16GB,
				"proc/self/cgroup":         "0::/tenant2/service\n",
				"proc/self/mountinfo":      "47 45 0:31 /tenant /sys/fs/cgroup rw - cgroup2 cgroup rw\n",
				"sys/fs/cgroup/memory.max": "268435456\n",
			},
			want: Memory{Bytes: 16384 * mb},
		},
		{
			name: "mount point limit when membership is unreadable",
			files: map[string]string{
				"proc/meminfo":        meminfo16GB,
				"proc/self/mountinfo": "47 45 0:31 /tenant /limits rw - cgroup2 cgroup rw\n",
				"limits/memory.max":   "268435456\n",
			},
			want: Memory{Bytes: 256 * mb, Limited: true},
		},
		{
			name: "limit on a parent slice",
			files: map[string]string{
				"proc/meminfo":     meminfo16GB,
				"proc/self/cgroup": "0::/apps.slice/traceway.service\n",
				"sys/fs/cgroup/apps.slice/traceway.service/memory.max": "4294967296\n",
				"sys/fs/cgroup/apps.slice/memory.max":                  "2147483648\n",
			},
			want: Memory{Bytes: 2048 * mb, Limited: true},
		},
		{
			name: "cgroup v1 container, whose path only exists on the host",
			files: map[string]string{
				"proc/meminfo":     meminfo16GB,
				"proc/self/cgroup": "11:cpu,cpuacct:/docker/abc\n9:memory:/docker/abc\n0::/system.slice/containerd.service\n",
				"sys/fs/cgroup/memory/memory.limit_in_bytes": "1073741824\n",
			},
			want: Memory{Bytes: 1024 * mb, Limited: true},
		},
		{
			name: "cgroup v1 without a limit",
			files: map[string]string{
				"proc/meminfo":     meminfo16GB,
				"proc/self/cgroup": "9:memory:/docker/abc\n",
				"sys/fs/cgroup/memory/memory.limit_in_bytes": noLimitV1,
			},
			want: Memory{Bytes: 16384 * mb},
		},
		{
			name: "limit above the host's memory",
			files: map[string]string{
				"proc/meminfo":             meminfo16GB,
				"proc/self/cgroup":         "0::/\n",
				"sys/fs/cgroup/memory.max": "68719476736\n",
			},
			want: Memory{Bytes: 16384 * mb},
		},
		{
			name: "process outside its cgroup namespace",
			files: map[string]string{
				"proc/meminfo":             meminfo16GB,
				"proc/self/cgroup":         "0::/../other\n",
				"sys/fs/cgroup/memory.max": "1073741824\n",
			},
			want: Memory{Bytes: 1024 * mb, Limited: true},
		},
		{
			name: "limit readable, cgroup path and host memory not",
			files: map[string]string{
				"sys/fs/cgroup/memory.max": "1073741824\n",
			},
			want: Memory{Bytes: 1024 * mb, Limited: true},
		},
		{
			name: "unreadable values",
			files: map[string]string{
				"proc/meminfo":             "MemTotal: lots kB\n",
				"proc/self/cgroup":         "nonsense\n",
				"sys/fs/cgroup/memory.max": "0\n",
			},
			want: Memory{},
		},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			if got := detect(fakeRoot(t, tt.files)); got != tt.want {
				t.Errorf("detect = %+v, want %+v", got, tt.want)
			}
		})
	}
}

func TestDetect_ThisMachine(t *testing.T) {
	if runtime.GOOS != "linux" {
		t.Skip("memory is only read on Linux")
	}
	if Detect().Bytes <= 0 {
		t.Error("Detect found no memory size")
	}
}

func TestMemoryString(t *testing.T) {
	for want, memory := range map[string]Memory{
		"an unknown amount of memory":      {},
		"a cgroup memory limit of 1024 MB": {Bytes: 1024 * mb, Limited: true},
		"957 MB of host memory":            {Bytes: 957*mb + 4096},
	} {
		if got := memory.String(); got != want {
			t.Errorf("String() = %q, want %q", got, want)
		}
	}
}
