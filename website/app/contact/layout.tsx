import type { Metadata } from "next";
import type { ReactNode } from "react";

export const metadata: Metadata = {
  title: "Contact the Traceway Team",
  description:
    "Get in touch with the Traceway team about observability for your application, or get started with a free Traceway Cloud account.",
};

export default function ContactLayout({ children }: { children: ReactNode }) {
  return children;
}
