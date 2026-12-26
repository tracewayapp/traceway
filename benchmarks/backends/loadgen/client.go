package main

import (
	"bytes"
	"encoding/json"
	"io"
	"net/http"
	"strconv"
	"time"
)

type request struct {
	method, path, token string
	body                []byte
	otlp                bool
	items               int
}

var client = &http.Client{
	Timeout:   60 * time.Second,
	Transport: &http.Transport{MaxIdleConnsPerHost: 512, MaxConnsPerHost: 512},
}

// send reads the whole answer. problem is empty for a 2xx, else the status or "transport".
func send(r *request) (problem string, answer []byte) {
	q, err := http.NewRequest(r.method, *target+r.path, bytes.NewReader(r.body))
	if err != nil {
		fail(err)
	}
	if r.token != "" {
		q.Header.Set("Authorization", "Bearer "+r.token)
	}
	if r.otlp {
		q.Header.Set("Content-Type", "application/x-protobuf")
		q.Header.Set("Content-Encoding", "gzip")
	} else {
		q.Header.Set("Content-Type", "application/json")
	}
	p, err := client.Do(q)
	if err != nil {
		return "transport", nil
	}
	defer p.Body.Close()
	answer, err = io.ReadAll(p.Body)
	if err != nil {
		return "transport", nil
	}
	if p.StatusCode/100 != 2 {
		return strconv.Itoa(p.StatusCode), answer
	}
	return "", answer
}

// call is a request of the setup: the benchmark ends when it is refused.
func call(method, path, token string, body, answer any) {
	raw, err := json.Marshal(body)
	if err != nil {
		fail(err)
	}
	problem, got := send(&request{method: method, path: path, token: token, body: raw})
	if problem != "" {
		fail(method, path, problem, string(got))
	}
	if err := json.Unmarshal(got, answer); err != nil {
		fail(method, path, err)
	}
}
