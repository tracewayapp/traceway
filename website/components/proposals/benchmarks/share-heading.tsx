import { cn } from "@/lib/utils";
import { SectionShareLink } from "@/components/section-share-link";

// A plain two-tone heading with the share button beside it, never above it.
export function ShareHeading({
  id,
  title,
  description,
  className,
}: {
  id: string;
  title: React.ReactNode;
  description?: React.ReactNode;
  className?: string;
}) {
  return (
    <div className={cn("mb-10 md:mb-12", className)}>
      <div className="flex flex-wrap items-end justify-between gap-x-6 gap-y-3">
        <h2 className="max-w-3xl">{title}</h2>
        <SectionShareLink id={id} className="mb-1.5" />
      </div>
      {description ? (
        <p
          className="mt-4 max-w-xl text-base text-pretty md:text-lg"
          style={{ color: "var(--fg-2)" }}
        >
          {description}
        </p>
      ) : null}
    </div>
  );
}
