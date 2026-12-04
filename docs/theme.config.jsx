import { useRouter } from "next/router";
import SdkSelector from "./components/SdkSelector";
import HiddenItem from "./components/HiddenItem";
import { LearnSidebarTitle } from "./components/LearnSidebar";
import { useSdk } from "./components/SdkContext";
import Holiday from "./components/Holiday";
import ThemeToggle from "./components/ThemeToggle";
import GivingStrip from "./components/GivingStrip";

// Keyed by the first path segment after /client/. Every OTel-based backend guide
// now lives under /client/otel/*, so the whole backend story is one `otel` entry.
const SDK_VISIBILITY = {
  otel: "otel",
  react: "js-react",
  "react-native": "react-native",
  vue: "js-vue",
  svelte: "js-svelte",
  jquery: "js-jquery",
  "js-sdk": ["js-react", "js-vue", "js-svelte", "js-jquery", "js-generic"],
  openrouter: "openrouter",
  flutter: "flutter",
  android: "android",
  ios: "ios",
};

export default {
  logoLink: "https://tracewayapp.com",
  logo: function Logo() {
    return (
      <img
        src="/traceway-logo-white.png"
        alt="Traceway"
        style={{ height: "28px" }}
      />
    );
  },
  project: {
    link: "https://github.com/tracewayapp/traceway",
  },
  docsRepositoryBase: "https://github.com/tracewayapp/traceway/tree/main/docs",
  footer: {
    text: function FooterText() {
      return (
        <div style={{ display: "flex", flexDirection: "column", gap: "4px" }}>
          <Holiday
            src="/holiday/peppermint-divider.svg"
            width={256}
            height={46}
            style={{ width: "180px", height: "auto", marginLeft: "-6px" }}
          />
          <span>{new Date().getFullYear()} Traceway. All rights reserved.</span>
        </div>
      );
    },
  },
  useNextSeoProps() {
    const { asPath } = useRouter();
    const cleanPath = asPath.split("?")[0].split("#")[0];
    return {
      titleTemplate: "%s - Traceway Docs",
      canonical: `https://docs.tracewayapp.com${cleanPath === "/" ? "" : cleanPath}`,
    };
  },
  // The season's review ask. Changing the key shows it again to everyone who
  // dismissed it, so keep it for the whole season.
  banner: {
    key: "traceway-giving-2026",
    dismissible: true,
    text: <GivingStrip />,
  },
  head: (
    <>
      <meta name="viewport" content="width=device-width, initial-scale=1.0" />
      <meta
        name="description"
        content="Traceway - Error tracking and monitoring platform"
      />
      <meta name="theme-color" content="#1f4fe0" />
      <meta name="color-scheme" content="light dark" />
      <link rel="icon" type="image/svg+xml" href="/favicon.svg" />
      <link rel="alternate icon" href="/favicon.ico" sizes="any" />
      <link rel="apple-touch-icon" href="/apple-touch-icon.png" />
    </>
  ),
  // Masthead cobalt #1f4fe0 ≈ hsl(225, 76%, 50%)
  primaryHue: 225,
  primarySaturation: 76,
  // Nextra's own theme switch (sidebar footer and mobile menu) stays off: the
  // one switch is ThemeToggle in the masthead.
  darkMode: false,
  nextThemes: {
    defaultTheme: "system",
    // A new key, so readers start on their system setting instead of a
    // value stored while the docs were dark only.
    storageKey: "traceway-docs-theme",
  },
  navbar: {
    extraContent: <ThemeToggle />,
  },
  sidebar: {
    defaultMenuCollapseLevel: 1,
    toggleButton: true,
    titleComponent({ title, type, route }) {
      if (type === "separator" && title === "sdk-selector") {
        return <SdkSelector />;
      }

      const segment = route?.startsWith("/client")
        ? route.split("/").filter(Boolean)[1]
        : undefined;
      const requiredSdk = segment ? SDK_VISIBILITY[segment] : undefined;
      if (requiredSdk !== undefined) {
        return <SdkGuard requiredSdk={requiredSdk}>{title}</SdkGuard>;
      }

      return <LearnSidebarTitle title={title} type={type} route={route} />;
    },
  },
  toc: {
    backToTop: true,
  },
  editLink: {
    text: "Edit this page on GitHub",
  },
  feedback: {
    content: null,
  },
};

function SdkGuard({ requiredSdk, children }) {
  const { sdk } = useSdk();
  if (!sdk) {
    return <HiddenItem />;
  }
  let visible;
  if (Array.isArray(requiredSdk)) {
    visible = requiredSdk.includes(sdk);
  } else if (requiredSdk.endsWith("-")) {
    visible = sdk.startsWith(requiredSdk);
  } else {
    visible = sdk === requiredSdk;
  }
  if (!visible) {
    return <HiddenItem />;
  }
  return <>{children}</>;
}
