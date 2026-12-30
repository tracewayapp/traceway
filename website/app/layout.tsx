import { SiteHeader } from "@/components/site-header";
import { SiteFooter } from "@/components/site-footer";
import { MotionPolish } from "@/components/motion-polish";
import { CookieConsent } from "@/components/cookie-consent";
import { ReferralCapture } from "@/components/referral-capture";
import { HOLIDAY_SEASON_SCRIPT } from "@/components/holiday";
import { SITE_OPEN_GRAPH } from "@/lib/share";
import type { Metadata } from "next";
import localFont from "next/font/local";
import "./globals.css";

const inter = localFont({
  src: "../node_modules/@fontsource-variable/inter/files/inter-latin-wght-normal.woff2",
  weight: "100 900",
  variable: "--font-inter",
  display: "swap",
  adjustFontFallback: "Arial",
});

const jetbrainsMono = localFont({
  src: "../node_modules/@fontsource-variable/jetbrains-mono/files/jetbrains-mono-latin-wght-normal.woff2",
  weight: "100 800",
  variable: "--font-jetbrains-mono",
  display: "swap",
  preload: true,
});

const ibmPlexMono = localFont({
  src: [
    {
      path: "../node_modules/@fontsource/ibm-plex-mono/files/ibm-plex-mono-latin-400-normal.woff2",
      weight: "400",
      style: "normal",
    },
    {
      path: "../node_modules/@fontsource/ibm-plex-mono/files/ibm-plex-mono-latin-500-normal.woff2",
      weight: "500",
      style: "normal",
    },
    {
      path: "../node_modules/@fontsource/ibm-plex-mono/files/ibm-plex-mono-latin-600-normal.woff2",
      weight: "600",
      style: "normal",
    },
  ],
  variable: "--font-ibm-plex-mono",
  display: "swap",
  preload: false,
});

// Dark-only site, no theme toggle.

export const metadata: Metadata = {
  metadataBase: new URL("https://tracewayapp.com"),
  alternates: {
    canonical: "./",
  },
  title: "Traceway · Your OpenTelemetry home",
  description:
    "Bring your data. Get the whole picture. Open-source observability. Self-host or run on Traceway Cloud.",
  openGraph: SITE_OPEN_GRAPH,
  icons: {
    icon: [
      { url: "/favicon.svg", type: "image/svg+xml" },
      { url: "/favicon.ico", sizes: "any" },
    ],
    apple: "/apple-touch-icon.png",
  },
};

export default function RootLayout({
  children,
}: Readonly<{
  children: React.ReactNode;
}>) {
  return (
    <html
      lang="en"
      className={`${inter.variable} ${jetbrainsMono.variable} ${ibmPlexMono.variable}`}
      suppressHydrationWarning
    >
      <body className="antialiased">
        {/* Isolate the pre-paint script so React can't match it to scripts injected into head or body. */}
        <div hidden>
          <script dangerouslySetInnerHTML={{ __html: HOLIDAY_SEASON_SCRIPT }} />
        </div>
        <SiteHeader />
        {children}
        <SiteFooter />
        <MotionPolish />
        <ReferralCapture />
        <CookieConsent />
      </body>
    </html>
  );
}
