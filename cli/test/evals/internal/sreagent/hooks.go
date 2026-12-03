package sreagent

import (
	"encoding/json"
	"fmt"
	"io"
	"net"
	"os"
	"path/filepath"
	"sync"
	"time"
)

// The agent runs registered hooks on what the coding tool does: a command
// per event, with the event on standard input. The benchmark registers one
// hook, `twevals __hook <socket>`, which hands the event to the run that is
// waiting on the socket and prints its reply. That is how a run counts the
// tool's Traceway queries against the case's budget, runs a case's own hooks
// between two of the tool's commands, and answers the tool's questions.

// HookCommand is the hidden twevals command the agent runs as its hook.
const HookCommand = "__hook"

// Reply is what a hook tells the agent.
type Reply struct {
	// Action "stop" ends the coding tool at once.
	Action string `json:"action,omitempty"`
	Reason string `json:"reason,omitempty"`
	// Answer is the reply to a question.
	Answer string `json:"answer,omitempty"`
}

// Handler receives the events of one run, one at a time, in order. A
// traceway call or a question is handled before the tool sees its command
// return.
type Handler func(Event) Reply

// HookServer waits for the agent's hook on a unix socket.
type HookServer struct {
	Path string
	ln   net.Listener
	dir  string
	wg   sync.WaitGroup
}

// ServeHooks starts a server for one run.
func ServeHooks(handle Handler) (*HookServer, error) {
	// A unix socket path is limited to about 100 bytes, so it gets a short
	// folder of its own.
	dir, err := os.MkdirTemp("", "twh")
	if err != nil {
		return nil, err
	}
	path := filepath.Join(dir, "s")
	ln, err := net.Listen("unix", path)
	if err != nil {
		os.RemoveAll(dir)
		return nil, err
	}
	s := &HookServer{Path: path, ln: ln, dir: dir}
	var mu sync.Mutex
	s.wg.Add(1)
	go func() {
		defer s.wg.Done()
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			s.wg.Add(1)
			go func() {
				defer s.wg.Done()
				defer conn.Close()
				// The agent writes one event and waits for the reply; a
				// connection that stalls is dropped rather than blocking
				// Close at the end of the run.
				_ = conn.SetDeadline(time.Now().Add(time.Minute))
				var e Event
				if json.NewDecoder(conn).Decode(&e) != nil {
					return
				}
				mu.Lock()
				reply := handle(e)
				mu.Unlock()
				_ = json.NewEncoder(conn).Encode(reply)
			}()
		}
	}()
	return s, nil
}

// Close stops the server once the events in flight are handled.
func (s *HookServer) Close() {
	s.ln.Close()
	s.wg.Wait()
	os.RemoveAll(s.dir)
}

// HookMain is the hook: `twevals __hook <socket>`. A hook that cannot reach
// its run prints nothing, which the agent reads as "carry on".
func HookMain(args []string) int {
	if len(args) != 1 {
		fmt.Fprintln(os.Stderr, "usage: twevals "+HookCommand+" <socket>")
		return 2
	}
	event, err := io.ReadAll(os.Stdin)
	if err != nil {
		return 1
	}
	conn, err := net.Dial("unix", args[0])
	if err != nil {
		return 0
	}
	defer conn.Close()
	if _, err := conn.Write(append(event, '\n')); err != nil {
		return 0
	}
	if uc, ok := conn.(*net.UnixConn); ok {
		_ = uc.CloseWrite()
	}
	_, _ = io.Copy(os.Stdout, conn)
	return 0
}
