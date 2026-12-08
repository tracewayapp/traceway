"use client";

import { useEffect, useRef, useState } from "react";
import { Code2, Maximize, Pause, Play, RotateCcw, Smartphone } from "lucide-react";
import type RrwebPlayer from "rrweb-player";
import type { RRwebPlayerOptions } from "rrweb-player";
import "rrweb-player/dist/style.css";

type Player = RrwebPlayer & {
  $set: (size: { width: number; height: number }) => void;
  $destroy: () => void;
};

const frames = [
  ["_ChatScreenState._onSendPressed", "screens/chat_screen.dart:121:18"],
  ["ConversationRepository.sendMessage", "data/conversation_repository.dart:64:24"],
  ["StreamedResponse.parseChunk", "data/streamed_response.dart:41:12"],
  ["ApiClient.streamCompletion", "data/api_client.dart:90:20"],
];

function timestamp(ms: number) {
  return `${Math.floor(ms / 60000)}:${String(Math.floor(ms / 1000) % 60).padStart(2, "0")}`;
}

export function FlutterReplayShowcase() {
  const screen = useRef<HTMLDivElement>(null);
  const stage = useRef<HTMLDivElement>(null);
  const player = useRef<Player | null>(null);
  const [playing, setPlaying] = useState(false);
  const [elapsed, setElapsed] = useState(0);
  const [duration, setDuration] = useState(0);
  const [speed, setSpeed] = useState(1);
  const [failed, setFailed] = useState(false);
  const [canFullscreen, setCanFullscreen] = useState(false);

  useEffect(() => {
    const target = screen.current!;
    const abort = new AbortController();
    let resize: ResizeObserver | undefined;
    setCanFullscreen(document.fullscreenEnabled);

    async function load() {
      const [{ default: PlayerCtor }, response] = await Promise.all([
        import("rrweb-player"),
        fetch("/events.json", { signal: abort.signal }),
      ]);
      if (!response.ok) throw new Error("Recording unavailable");
      const events: RRwebPlayerOptions["props"]["events"] = await response.json();
      if (abort.signal.aborted) return;
      const instance = new PlayerCtor({
        target,
        props: {
          events,
          width: target.clientWidth,
          height: target.clientHeight,
          maxScale: 0,
          autoPlay: false,
          skipInactive: false,
          showController: false,
          mouseTail: false,
        },
      }) as Player;
      player.current = instance;
      const total = instance.getMetaData().totalTime;
      setDuration(total);
      instance.addEventListener("ui-update-current-time", ({ payload }) =>
        setElapsed(Math.min(total, Math.floor(payload))),
      );
      instance.addEventListener("ui-update-player-state", ({ payload }) => setPlaying(payload === "playing"));
      instance.addEventListener("finish", () => {
        setElapsed(total);
        setPlaying(false);
      });
      instance.goto(0, false);
      resize = new ResizeObserver(() => {
        instance.$set({ width: target.clientWidth, height: target.clientHeight });
        instance.triggerResize();
      });
      resize.observe(target);
    }

    load().catch(() => {
      if (!abort.signal.aborted) setFailed(true);
    });
    return () => {
      abort.abort();
      resize?.disconnect();
      player.current?.getReplayer().destroy();
      player.current?.$destroy();
      player.current = null;
    };
  }, []);

  const ended = duration > 0 && elapsed >= duration;
  function toggle() {
    if (playing) player.current?.pause();
    else player.current?.goto(ended ? 0 : elapsed, true);
  }

  return (
    <section
      id="mobile-replay"
      aria-label="Mobile session replay and sample Dart stack trace"
      className="wrap pb-14 md:pb-20"
    >
      <div className="overflow-hidden rounded-xl border border-hair-2 bg-[var(--ink-1)] shadow-2xl">
        <div className="flex items-center gap-2 border-b border-hair-2 px-4 py-3 text-xs text-fg-2 sm:px-6">
          <Smartphone size={15} aria-hidden />
          <span className="text-fg-0">Example Flutter issue</span>
        </div>
        <div className="grid md:grid-cols-[1fr_1.08fr]">
          <div
            ref={stage}
            className="grid min-w-0 grid-rows-[1fr_auto] bg-[#16191f] fullscreen:h-full fullscreen:w-full"
          >
            <div className="grid min-h-0 place-items-center px-5 py-5 sm:py-7">
              <div className="rounded-[24px] border border-white/15 bg-[#07080c] p-[5px] shadow-xl">
                <div
                  ref={screen}
                  className="flutter-replay-mount relative aspect-[9/16] w-[211px] lg:w-[224px] overflow-hidden rounded-[19px] bg-[#292825] [*:fullscreen_&]:w-[min(85vw,calc((100dvh_-_150px)*0.5625))]"
                >
                  {duration === 0 && (
                    <span
                      role="status"
                      className="absolute inset-0 grid place-items-center text-center text-xs text-white/70"
                    >
                      {failed ? "Recording unavailable" : "Loading recording…"}
                    </span>
                  )}
                </div>
              </div>
            </div>
            <div className="border-t border-hair-2 bg-[var(--ink-1)] px-4 py-3 sm:px-6">
              <div className="flex items-center gap-3">
                <button
                  type="button"
                  onClick={toggle}
                  disabled={!duration}
                  aria-label={playing ? "Pause recording" : ended ? "Replay recording" : "Play recording"}
                  className="grid size-9 shrink-0 place-items-center rounded-full bg-white text-black disabled:opacity-40"
                >
                  {playing ? (
                    <Pause size={15} fill="currentColor" />
                  ) : ended ? (
                    <RotateCcw size={15} />
                  ) : (
                    <Play size={15} fill="currentColor" />
                  )}
                </button>
                <input
                  type="range"
                  min={0}
                  max={duration || 1}
                  step={1}
                  value={elapsed}
                  disabled={!duration}
                  aria-label="Seek recording"
                  aria-valuetext={timestamp(elapsed)}
                  onChange={(e) => player.current?.goto(Number(e.target.value), playing)}
                  onKeyDown={(e) => {
                    const offsets: Record<string, number> = {
                      ArrowLeft: -1000,
                      ArrowDown: -1000,
                      ArrowRight: 1000,
                      ArrowUp: 1000,
                    };
                    const offset = offsets[e.key];
                    if (offset === undefined) return;
                    e.preventDefault();
                    const position = Number(e.currentTarget.value) + offset;
                    player.current?.goto(Math.max(0, Math.min(duration, position)), playing);
                  }}
                  className="min-w-0 flex-1 cursor-pointer accent-[#7798ff]"
                />
                <span className="whitespace-nowrap font-mono text-xs tabular-nums text-fg-1">
                  {timestamp(elapsed)} / {timestamp(duration)}
                </span>
              </div>
              <div className="mt-2 flex items-center justify-between gap-3">
                <div role="group" aria-label="Playback speed" className="flex gap-1">
                  {[1, 2, 4, 8].map((rate) => (
                    <button
                      key={rate}
                      type="button"
                      aria-label={`Play at ${rate}× speed`}
                      aria-pressed={rate === speed}
                      disabled={!duration}
                      onClick={() => {
                        player.current?.setSpeed(rate);
                        setSpeed(rate);
                      }}
                      className="rounded px-2 py-1 font-mono text-xs text-fg-2 hover:text-fg-0 aria-pressed:bg-white/10 aria-pressed:text-fg-0"
                    >
                      {rate}×
                    </button>
                  ))}
                </div>
                {canFullscreen && (
                  <button
                    type="button"
                    aria-label="Toggle fullscreen"
                    onClick={() =>
                      document.fullscreenElement
                        ? document.exitFullscreen()
                        : stage.current?.requestFullscreen()
                    }
                    className="grid size-8 place-items-center rounded text-fg-1 hover:bg-white/10"
                  >
                    <Maximize size={15} />
                  </button>
                )}
              </div>
            </div>
          </div>
          <div className="min-w-0 self-stretch border-t border-hair-2 p-5 sm:p-8 md:border-l md:border-t-0 lg:p-10">
            <div className="flex items-center gap-2 text-sm text-fg-2">
              <Code2 size={16} aria-hidden /> Dart stack trace
            </div>
            <h2 className="mt-5 break-words font-mono text-[26px] text-fg-0 sm:text-[32px]">_TypeError</h2>
            <p className="mt-2 max-w-md font-mono text-sm leading-relaxed text-fg-1">
              {"type 'Null' is not a subtype of type 'String' in type cast"}
            </p>
            <ol className="mt-6 border-y border-hair-2">
              {frames.map(([name, file]) => (
                <li
                  key={name}
                  className="border-b border-hair px-3 py-3 font-mono text-xs leading-relaxed [overflow-wrap:anywhere] last:border-0 first:border-l-2 first:border-l-[#7798ff] first:bg-white/5"
                >
                  <span className="block text-fg-0">{name}</span>
                  <span className="text-fg-2">{file}</span>
                </li>
              ))}
            </ol>
          </div>
        </div>
      </div>
    </section>
  );
}
