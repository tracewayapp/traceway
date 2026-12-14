"use client";
import "./core-web-vitals.css";

import { useCallback, useEffect, useRef, useState, type MouseEvent, type ReactNode } from "react";
import { flushSync } from "react-dom";

type Rating = "good" | "ni" | "poor";

const IMAGE_MS = 900;
const SLOW_IMAGE_MS = 4300;
const BANNER_MS = 1600;
const FAST_HANDLER_MS = 8;
const SLOW_HANDLER_MS = 650;
const ADDED_MS = 1200;
const SWITCHES = ["Brown", "Red", "Blue"];
const PRODUCT_IMAGE = "/blog/core-web-vitals-in-plain-words/keyboard.webp";

const rateLcp = (ms: number): Rating => (ms <= 2500 ? "good" : ms <= 4000 ? "ni" : "poor");
const rateInp = (ms: number): Rating => (ms <= 200 ? "good" : ms <= 500 ? "ni" : "poor");
const rateCls = (score: number): Rating => (score <= 0.1 ? "good" : score <= 0.25 ? "ni" : "poor");
const RATING_LABEL: Record<Rating, string> = { good: "good", ni: "needs improvement", poor: "poor" };

function busy(ms: number) {
  const end = performance.now() + ms;
  while (performance.now() < end) {
  }
}

function afterPaint(fn: () => void) {
  requestAnimationFrame(() => setTimeout(fn, 0));
}

type Inp = { total: number; delay: number; processing: number; presentation: number };

export function ShopPlayground({ imageSrc = PRODUCT_IMAGE }: { imageSrc?: string }) {
  const [slowImage, setSlowImage] = useState(false);
  const [slowClick, setSlowClick] = useState(false);
  const [lateBanner, setLateBanner] = useState(false);
  const [imageLoaded, setImageLoaded] = useState(false);
  const [bannerShown, setBannerShown] = useState(false);
  const [cart, setCart] = useState(0);
  const [added, setAdded] = useState(false);
  const [switchType, setSwitchType] = useState("Brown");
  const [lcp, setLcp] = useState<number | null>(null);
  const [inp, setInp] = useState<Inp | null>(null);
  const [cls, setCls] = useState(0);

  const pageRef = useRef<HTMLDivElement>(null);
  const productRef = useRef<HTMLDivElement>(null);
  const startedAt = useRef(0);
  const timers = useRef<ReturnType<typeof setTimeout>[]>([]);
  const addedTimer = useRef<ReturnType<typeof setTimeout> | null>(null);
  const imageReady = useRef<Promise<void> | null>(null);
  const settings = useRef({ slowImage: false, slowClick: false, lateBanner: false });

  const clearTimers = useCallback(() => {
    timers.current.forEach(clearTimeout);
    timers.current = [];
  }, []);

  const startLoad = useCallback(() => {
    clearTimers();
    startedAt.current = performance.now();
    const { slowImage: slow, lateBanner: late } = settings.current;

    if (!imageReady.current) {
      const img = new Image();
      img.src = imageSrc;
      imageReady.current = img.decode().catch(() => undefined);
    }
    const ready = imageReady.current;
    timers.current.push(
      setTimeout(() => {
        ready.then(() => {
          setImageLoaded(true);
          afterPaint(() => setLcp(performance.now() - startedAt.current));
        });
      }, slow ? SLOW_IMAGE_MS : IMAGE_MS),
    );

    timers.current.push(
      setTimeout(() => {
        const page = pageRef.current;
        const product = productRef.current;
        if (!page || !product) return;
        const before = product.getBoundingClientRect();
        flushSync(() => setBannerShown(true));
        const after = product.getBoundingClientRect();
        const frame = page.getBoundingClientRect();
        const dy = after.top - before.top;
        if (!late || dy <= 0) {
          setCls(0);
          return;
        }
        const top = Math.max(frame.top, Math.min(before.top, after.top));
        const bottom = Math.min(frame.bottom, Math.max(before.bottom, after.bottom));
        const impact = (Math.max(0, bottom - top) * Math.min(before.width, frame.width)) / (frame.width * frame.height);
        const distance = dy / Math.max(frame.width, frame.height);
        setCls(impact * distance);
      }, BANNER_MS),
    );
  }, [clearTimers, imageSrc]);

  useEffect(() => {
    startLoad();
    return () => {
      clearTimers();
      if (addedTimer.current) clearTimeout(addedTimer.current);
    };
  }, [startLoad, clearTimers]);

  function reload() {
    pageRef.current?.scrollTo(0, 0);
    setImageLoaded(false);
    setBannerShown(false);
    setCart(0);
    setAdded(false);
    setLcp(null);
    setInp(null);
    setCls(0);
    startLoad();
  }

  function toggle(key: "slowImage" | "slowClick" | "lateBanner", value: boolean) {
    settings.current = { ...settings.current, [key]: value };
    if (key === "slowImage") setSlowImage(value);
    if (key === "slowClick") setSlowClick(value);
    if (key === "lateBanner") setLateBanner(value);
    reload();
  }

  function addToCart(e: MouseEvent<HTMLButtonElement>) {
    const input = e.nativeEvent.timeStamp;
    const handlerStart = performance.now();
    busy(settings.current.slowClick ? SLOW_HANDLER_MS : FAST_HANDLER_MS);
    setCart((n) => n + 1);
    setAdded(true);
    const handlerEnd = performance.now();
    afterPaint(() => {
      const painted = performance.now();
      const press = {
        delay: Math.max(0, handlerStart - input),
        processing: handlerEnd - handlerStart,
        presentation: Math.max(0, painted - handlerEnd),
        total: 0,
      };
      press.total = press.delay + press.processing + press.presentation;
      setInp((worst) => (worst && worst.total >= press.total ? worst : press));
      if (addedTimer.current) clearTimeout(addedTimer.current);
      addedTimer.current = setTimeout(() => setAdded(false), ADDED_MS);
    });
  }

  const lcpValue = lcp === null ? null : `${(lcp / 1000).toFixed(2)} s`;
  const inpDetail = inp
    ? `${Math.round(inp.delay)} ms waiting, ${Math.round(inp.processing)} ms in the click handler, ${Math.round(inp.presentation)} ms drawing`
    : undefined;

  return (
    <div className="cwv-play">
      <div className="cwv-break" role="group" aria-label="Break the page">
        <span>Break it:</span>
        <Toggle on={slowImage} onClick={() => toggle("slowImage", !slowImage)}>
          Slow main image
        </Toggle>
        <Toggle on={slowClick} onClick={() => toggle("slowClick", !slowClick)}>
          Long task on click
        </Toggle>
        <Toggle on={lateBanner} onClick={() => toggle("lateBanner", !lateBanner)}>
          Late banner
        </Toggle>
      </div>

      <div className="cwv-vitals" role="status" aria-live="polite">
        <Vital name="LCP" value={lcpValue} rating={lcp === null ? null : rateLcp(lcp)} empty="loading…" />
        <Vital
          name="INP"
          value={inp === null ? null : `${Math.round(inp.total)} ms`}
          rating={inp === null ? null : rateInp(inp.total)}
          empty="click Add to cart"
          detail={inpDetail}
        />
        <Vital name="CLS" value={bannerShown ? cls.toFixed(2) : null} rating={bannerShown ? rateCls(cls) : null} empty="…" />
      </div>

      <div className="cwv-frame">
        <div className="cwv-frame-bar">
          <i aria-hidden="true" />
          <i aria-hidden="true" />
          <i aria-hidden="true" />
          <button type="button" className="cwv-reload" onClick={reload} aria-label="Reload page" title="Reload page">
            <svg viewBox="0 0 24 24" width="15" height="15" aria-hidden="true">
              <path
                d="M20 11a8 8 0 1 0-2.3 5.7M20 4v7h-7"
                fill="none"
                stroke="currentColor"
                strokeWidth="2.2"
                strokeLinecap="round"
                strokeLinejoin="round"
              />
            </svg>
          </button>
          <span className="cwv-address">shoply.example/products/mechanical-keyboard</span>
        </div>
        <div className="cwv-page" ref={pageRef}>
          <header className="cwv-store-head">
            <span className="cwv-store-logo">SHOPLY</span>
            <nav className="cwv-store-nav" aria-hidden="true">
              <span className="is-current">Keyboards</span>
              <span>Audio</span>
              <span>Desk</span>
              <span>Sale</span>
            </nav>
            <span className="cwv-store-icons" aria-hidden="true">
              <svg viewBox="0 0 24 24" width="18" height="18">
                <circle cx="11" cy="11" r="6.5" fill="none" stroke="currentColor" strokeWidth="1.8" />
                <path d="M16 16l4.5 4.5" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" />
              </svg>
              <span className="cwv-cart">
                <svg viewBox="0 0 24 24" width="18" height="18">
                  <path
                    d="M5 8h14l-1.2 11.2a1.5 1.5 0 0 1-1.5 1.3H7.7a1.5 1.5 0 0 1-1.5-1.3L5 8Z M9 8V6.5a3 3 0 0 1 6 0V8"
                    fill="none"
                    stroke="currentColor"
                    strokeWidth="1.8"
                    strokeLinejoin="round"
                  />
                </svg>
                {cart > 0 && <span className="cwv-cart-count">{cart}</span>}
              </span>
            </span>
          </header>
          {lateBanner && bannerShown && (
            <div className="cwv-promo">
              <span className="cwv-promo-kicker">Winter sale</span>
              <span className="cwv-promo-title">20% off every keyboard</span>
              <span className="cwv-promo-text">
                Use code <b>WINTER20</b> at checkout. Ends Sunday.
              </span>
              <span className="cwv-promo-button">Shop the sale</span>
            </div>
          )}
          <div className="cwv-below" ref={productRef}>
            <div className="cwv-crumbs">Home / Keyboards / Mechanical Keyboard</div>
            <div className="cwv-product">
              <div className={imageLoaded ? "cwv-photo" : "cwv-photo is-loading"}>
                {imageLoaded && (
                  // eslint-disable-next-line @next/next/no-img-element
                  <img src={imageSrc} alt="Mechanical keyboard on a marble desk" width={800} height={600} />
                )}
              </div>
              <div className="cwv-info">
                <span className="cwv-brand">Shoply Basics</span>
                <h4>Mechanical Keyboard</h4>
                <span className="cwv-rating">
                  <span aria-hidden="true">★★★★★</span> 4.8 · 214 reviews
                </span>
                <div className="cwv-price">€109.99</div>
                <div className="cwv-option">
                  <span className="cwv-option-label">Switches</span>
                  <div className="cwv-option-values">
                    {SWITCHES.map((s) => (
                      <button
                        key={s}
                        type="button"
                        className={s === switchType ? "is-selected" : undefined}
                        aria-pressed={s === switchType}
                        onClick={() => setSwitchType(s)}
                      >
                        {s}
                      </button>
                    ))}
                  </div>
                </div>
                <button type="button" className={added ? "cwv-add is-added" : "cwv-add"} onClick={addToCart}>
                  {added ? "Added to cart" : "Add to cart"}
                </button>
                <span className="cwv-ship">Free returns within 30 days. Ships in 2 days.</span>
              </div>
            </div>
          </div>
        </div>
      </div>
    </div>
  );
}

function Toggle({ on, onClick, children }: { on: boolean; onClick: () => void; children: ReactNode }) {
  return (
    <button type="button" className={on ? "cwv-toggle is-on" : "cwv-toggle"} aria-pressed={on} onClick={onClick}>
      {children}
    </button>
  );
}

function Vital({
  name,
  value,
  rating,
  empty,
  detail,
}: {
  name: string;
  value: string | null;
  rating: Rating | null;
  empty: string;
  detail?: string;
}) {
  return (
    <span className="cwv-vital" title={detail}>
      <b>{name}</b>
      {value === null || rating === null ? (
        <span className="cwv-vital-empty">{empty}</span>
      ) : (
        <>
          <span className="cwv-vital-value">{value}</span>
          <span className={`cwv-vital-rating is-${rating}`}>{RATING_LABEL[rating]}</span>
        </>
      )}
    </span>
  );
}
