"use client";

import { useEffect } from "react";
import { usePathname } from "next/navigation";

function observeOnce(
  elements: Iterable<HTMLElement>,
  rootMargin: string,
  onEnter: (el: HTMLElement) => void,
) {
  const list = Array.from(elements);
  if (list.length === 0) return () => {};

  const observer = new IntersectionObserver(
    (entries) => {
      for (const entry of entries) {
        if (!entry.isIntersecting) continue;
        const el = entry.target as HTMLElement;
        observer.unobserve(el);
        onEnter(el);
      }
    },
    { rootMargin },
  );

  for (const el of list) observer.observe(el);
  return () => observer.disconnect();
}

export function MotionPolish() {
  const pathname = usePathname();

  useEffect(() => {
    if (typeof window === "undefined") return;
    if (window.matchMedia("(prefers-reduced-motion: reduce)").matches) return;
    if (pathname?.startsWith("/blog") || pathname?.startsWith("/releases")) return;

    const cleanups: Array<() => void> = [];
    const rafIds: number[] = [];

    cleanups.push(
      observeOnce(
        document.querySelectorAll<HTMLElement>(".stats-strip .num"),
        "0px 0px -12% 0px",
        (el) => {
          const raw = (el.textContent ?? "").trim();
          const match = raw.match(/([\d.]+)/);
          if (!match) return;
          const target = parseFloat(match[1]);
          const prefix = raw.slice(0, match.index);
          const suffix = raw.slice((match.index ?? 0) + match[0].length);
          const isFloat = match[1].includes(".");
          const em = el.querySelector("em");
          const start = performance.now();
          const duration = 1600;

          const tick = (now: number) => {
            const t = Math.min(1, (now - start) / duration);
            const eased = 1 - (1 - t) * (1 - t);
            const v = target * eased;
            const formatted = isFloat ? v.toFixed(1) : String(Math.round(v));
            if (em) {
              em.textContent = `${formatted}${suffix}`;
            } else {
              el.textContent = `${prefix}${formatted}${suffix}`;
            }
            if (t < 1) {
              rafIds.push(requestAnimationFrame(tick));
            }
          };

          rafIds.push(requestAnimationFrame(tick));
        },
      ),
    );

    cleanups.push(
      observeOnce(
        document.querySelectorAll<HTMLElement>("[data-cost-mount]"),
        "0px 0px -20% 0px",
        (mount) => {
          const fills = mount.querySelectorAll<HTMLElement>(".cost-bar .fill");
          fills.forEach((f) => {
            if (!f.getAttribute("data-w")) return;
            f.style.width = "0%";
          });
          void mount.offsetWidth;
          rafIds.push(
            requestAnimationFrame(() => {
              fills.forEach((f) => {
                const target = f.getAttribute("data-w");
                if (!target) return;
                f.style.transition = "width 1.2s cubic-bezier(0.22, 1, 0.36, 1)";
                f.style.width = `${target}%`;
              });
            }),
          );
        },
      ),
    );

    const belowFoldTerms = Array.from(
      document.querySelectorAll<HTMLElement>(".term"),
    ).filter((term) => {
      const lines = term.querySelectorAll<HTMLElement>(".term-line");
      if (!lines.length) return false;
      return term.getBoundingClientRect().top > window.innerHeight * 0.9;
    });

    for (const term of belowFoldTerms) {
      term.querySelectorAll<HTMLElement>(".term-line").forEach((line) => {
        line.style.opacity = "0";
        line.style.transform = "translateX(-8px)";
      });
    }

    cleanups.push(
      observeOnce(belowFoldTerms, "0px 0px -20% 0px", (term) => {
        term.querySelectorAll<HTMLElement>(".term-line").forEach((line, i) => {
          const delay = i * 150;
          line.style.transition = `opacity 450ms cubic-bezier(0.25, 0.46, 0.45, 0.94) ${delay}ms, transform 450ms cubic-bezier(0.25, 0.46, 0.45, 0.94) ${delay}ms`;
          line.style.opacity = "1";
          line.style.transform = "translateX(0)";
        });
      }),
    );

    return () => {
      cleanups.forEach((fn) => fn());
      rafIds.forEach((id) => cancelAnimationFrame(id));
    };
  }, [pathname]);

  return null;
}
