import type { Metadata } from "next";

// Next replaces `openGraph` as a whole when a page sets its own, so a page
// that does must spread this in or its link preview loses the image.
export const SITE_OPEN_GRAPH = {
  siteName: "Traceway",
  type: "website",
  url: "./",
  images: [
    {
      url: "/og.png",
      width: 1200,
      height: 630,
      alt: "Traceway. Your OpenTelemetry home.",
    },
  ],
} satisfies Metadata["openGraph"];
