package main

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"net/http"
	"os"
	"os/exec"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
)

const sampleEvery = 50 * time.Millisecond

// memoryUse is a process's resident memory in bytes. Anon is what the process
// itself allocated. File is mapped file pages, which the kernel can take back,
// so it follows the size of the database rather than what the backend needs.
type memoryUse struct {
	Anon  int64
	File  int64
	Total int64
}

func parseProcStatus(status []byte) (memoryUse, error) {
	var use memoryUse
	fields := map[string]*int64{"RssAnon:": &use.Anon, "RssFile:": &use.File, "VmRSS:": &use.Total}
	found := 0
	for line := range strings.Lines(string(status)) {
		parts := strings.Fields(line)
		if len(parts) != 3 {
			continue
		}
		target, ok := fields[parts[0]]
		if !ok {
			continue
		}
		kb, err := strconv.ParseInt(parts[1], 10, 64)
		if err != nil {
			return memoryUse{}, fmt.Errorf("parse %q: %w", strings.TrimSpace(line), err)
		}
		*target = kb * 1024
		found++
	}
	if found != len(fields) {
		return memoryUse{}, errors.New("no RssAnon, RssFile and VmRSS in the process status")
	}
	return use, nil
}

// backendProcess is one run of the backend binary, with its memory and disk use
// sampled for as long as it lives.
type backendProcess struct {
	cmd     *exec.Cmd
	logPath string
	diskUse func() int64
	exited  chan struct{}

	mu       sync.Mutex
	last     memoryUse
	peak     memoryUse
	peakDisk int64
}

// startBackend runs the binary in dir with exactly the given environment. The
// backend loads a .env from its working directory, and a developer's shell may
// hold settings of its own, so neither may reach it.
func startBackend(binary, dir, logPath string, env []string, diskUse func() int64) (*backendProcess, error) {
	logFile, err := os.Create(logPath)
	if err != nil {
		return nil, err
	}
	defer logFile.Close()

	cmd := exec.Command(binary)
	cmd.Dir = dir
	cmd.Env = env
	cmd.Stdout = logFile
	cmd.Stderr = logFile
	if err := cmd.Start(); err != nil {
		return nil, err
	}
	p := &backendProcess{cmd: cmd, logPath: logPath, diskUse: diskUse, exited: make(chan struct{})}
	go func() {
		_ = cmd.Wait()
		close(p.exited)
	}()
	go p.sample()
	return p, nil
}

func (p *backendProcess) sample() {
	tick := time.NewTicker(sampleEvery)
	defer tick.Stop()
	for {
		p.sampleOnce()
		select {
		case <-p.exited:
			return
		case <-tick.C:
		}
	}
}

func (p *backendProcess) sampleOnce() {
	// A process that is exiting has no memory lines any more.
	if status, err := os.ReadFile(fmt.Sprintf("/proc/%d/status", p.cmd.Process.Pid)); err == nil {
		if use, err := parseProcStatus(status); err == nil {
			p.record(use, p.diskUse())
		}
	}
}

func (p *backendProcess) record(use memoryUse, disk int64) {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.last = use
	p.peak.Anon = max(p.peak.Anon, use.Anon)
	p.peak.File = max(p.peak.File, use.File)
	p.peak.Total = max(p.peak.Total, use.Total)
	p.peakDisk = max(p.peakDisk, disk)
}

func (p *backendProcess) currentMemory() memoryUse {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.last
}

func (p *backendProcess) peakUse() (memoryUse, int64) {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.peak, p.peakDisk
}

// resetPeak starts a new stage: the peak counts from what is in use now.
func (p *backendProcess) resetPeak() {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.peak = p.last
	p.peakDisk = 0
}

func (p *backendProcess) waitForLog(ctx context.Context, text string, timeout time.Duration) error {
	return p.waitFor(ctx, fmt.Sprintf("log line %q", text), timeout, func() bool {
		output, err := os.ReadFile(p.logPath)
		return err == nil && bytes.Contains(output, []byte(text))
	})
}

func (p *backendProcess) waitHealthy(ctx context.Context, client *http.Client, target string, timeout time.Duration) error {
	return p.waitFor(ctx, "GET /health", timeout, func() bool {
		// A stalled answer must not outlast the wait itself.
		ctx, cancel := context.WithTimeout(ctx, time.Second)
		defer cancel()
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, target+"/health", nil)
		if err != nil {
			return false
		}
		resp, err := client.Do(req)
		if err != nil {
			return false
		}
		resp.Body.Close()
		return resp.StatusCode == http.StatusOK
	})
}

func (p *backendProcess) waitFor(ctx context.Context, what string, timeout time.Duration, ready func() bool) error {
	deadline := time.After(timeout)
	for !ready() {
		select {
		case <-time.After(sampleEvery):
		case <-p.exited:
			return fmt.Errorf("the backend exited while waiting for %s", what)
		case <-deadline:
			return fmt.Errorf("no %s within %s", what, timeout)
		case <-ctx.Done():
			return ctx.Err()
		}
	}
	return nil
}

func (p *backendProcess) stop(timeout time.Duration) error {
	select {
	case <-p.exited:
		return errors.New("the backend exited on its own")
	default:
	}
	if err := p.cmd.Process.Signal(syscall.SIGTERM); err != nil {
		return err
	}
	select {
	case <-p.exited:
		return nil
	case <-time.After(timeout):
		p.kill()
		return fmt.Errorf("the backend did not stop within %s of SIGTERM", timeout)
	}
}

func (p *backendProcess) kill() {
	_ = p.cmd.Process.Kill()
	<-p.exited
}

// logTail is what a failed run prints, since the work directory is gone after it.
func (p *backendProcess) logTail(maxBytes int) string {
	output, err := os.ReadFile(p.logPath)
	if err != nil {
		return err.Error()
	}
	return string(output[max(0, len(output)-maxBytes):])
}
