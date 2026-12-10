import Image from "next/image";
import Link from "next/link";
import { ArrowRight, Play } from "lucide-react";

import { AI_CAN_SEE_PATH, AI_CAN_SEE_TITLE, AI_CAN_SEE_VIDEO } from "@/lib/ai-can-see";
import { cn } from "@/lib/utils";

// A link to the "Can't my AI just do this?" page that looks like the video it opens.
export function AiCanSeeCard({ className }: { className?: string }) {
  return (
    <Link
      href={AI_CAN_SEE_PATH}
      className={cn(
        "group flex w-full max-w-[520px] items-center gap-4 rounded-lg border border-hair-2 bg-ink-1 p-2.5 pr-5 transition-colors hover:bg-ink-2",
        className,
      )}
    >
      <span className="relative block aspect-video w-[112px] shrink-0 overflow-hidden rounded-md">
        <Image src={AI_CAN_SEE_VIDEO.poster} alt="" fill sizes="112px" className="object-cover" />
        <span className="absolute inset-0 grid place-items-center bg-black/30">
          <span className="grid size-8 place-items-center rounded-full bg-cobalt shadow-lg transition-transform group-hover:scale-110">
            <Play className="ml-0.5 size-3.5 fill-white text-white" />
          </span>
        </span>
      </span>
      <span className="min-w-0">
        <span className="block text-[15px] font-semibold text-fg-0">{AI_CAN_SEE_TITLE}</span>
        <span className="mt-0.5 block text-[13px] text-fg-3">Watch the {AI_CAN_SEE_VIDEO.seconds}-second video</span>
      </span>
      <ArrowRight className="ml-auto size-4 shrink-0 text-fg-3 transition-transform group-hover:translate-x-0.5" />
    </Link>
  );
}
