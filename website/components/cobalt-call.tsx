import { ArrowRight } from "lucide-react";
import { servicesPricing } from "@/lib/services-pricing";
import { GITHUB_URL } from "@/lib/links";

type CallLink = { label: string; text: string; href: string };

export function CobaltCall({
  title = "See it on your stack.",
  description = "Bring your architecture to a 30-minute call. We'll show you the parts you'd use.",
  docsHref = "https://docs.tracewayapp.com",
  links,
}: {
  title?: React.ReactNode;
  description?: React.ReactNode;
  docsHref?: string;
  links?: CallLink[];
}) {
  const items = links ?? [
    { label: "Start on Cloud", text: "cloud.tracewayapp.com", href: "https://cloud.tracewayapp.com/register" },
    { label: "Run it yourself", text: "github.com/tracewayapp/traceway", href: GITHUB_URL },
    { label: "Read the docs", text: "docs.tracewayapp.com", href: docsHref },
  ];
  return (
    <section className="band-cobalt">
      <div className="wrap py-24 md:py-32">
        <h2 className="cobalt-title">{title}</h2>
        <p className="mt-6 max-w-xl text-lg">{description}</p>
        <a
          href={servicesPricing.bookingUrl}
          target="_blank"
          rel="noopener noreferrer"
          className="btn cobalt-btn mt-10"
        >
          Book a 30-minute call <ArrowRight className="h-4 w-4" />
        </a>
        <div className="mt-14 grid gap-8 sm:grid-cols-3">
          {items.map((l) => (
            <a
              key={l.label}
              href={l.href}
              className="group block"
              {...(l.href.startsWith("http") ? { target: "_blank", rel: "noopener noreferrer" } : {})}
            >
              <span className="block text-sm font-semibold">{l.label}</span>
              <span className="mt-1 block break-words text-base opacity-90 group-hover:underline">{l.text}</span>
            </a>
          ))}
        </div>
      </div>
    </section>
  );
}
