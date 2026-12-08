import Image from "next/image";
import { Check } from "lucide-react";

const FACTS = ["One JSON file, never copied", "Unchecking removes the tab", "Its read-only links stop too"];

// Sharing a dashboard with projects: the real Apply to Projects dialog on a black panel.
export function ApplyToProjects() {
  return (
    <section className="py-20 md:py-24">
      <div className="wrap">
        <div className="grid items-end gap-6 md:grid-cols-[minmax(0,1fr)_auto] md:gap-12">
          <div>
            <h2 className="max-w-[20ch]">
              Share one dashboard <em>with every project that needs it.</em>
            </h2>
            <p className="muted mt-4 max-w-[46ch] text-pretty">
              An edit to its JSON shows up in every project at once, and a share link opens it read-only.
            </p>
          </div>
          <ul className="grid gap-2">
            {FACTS.map((f) => (
              <li key={f} className="flex items-center gap-2.5 text-[15px] text-fg-1">
                <Check className="size-4 shrink-0 text-ok" strokeWidth={2.5} aria-hidden />
                {f}
              </li>
            ))}
          </ul>
        </div>
        <div className="dark-tile mt-10 overflow-hidden rounded-3xl p-3 sm:p-5" style={{ background: "#05070c" }}>
          <Image
            src="/images/dashboards/dashboards-apply.webp"
            alt="The Apply to Projects dialog for Go Application: a Shared across projects warning and a checkbox for Shoply API, jQuery Frontend, Shoply Storefront, Traceway Monitoring, Flutter App, iOS App and Android App"
            width={1600}
            height={1000}
            className="block h-auto w-full rounded-xl"
          />
        </div>
      </div>
    </section>
  );
}
