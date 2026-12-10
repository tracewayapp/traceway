import { ArrowRight } from "lucide-react";

import { V06Receipt } from "@/components/home-variants/v06-receipt";
import { servicesPricing } from "@/lib/services-pricing";

// H06 turned into a section: the receipt of cancelled tools beside the booking button.
export function CancelReceipt() {
  return (
    <section
      data-proposal="contact-cancel-receipt"
      data-code="H06"
      data-title="Cancel something this month"
      className="border-t border-hair py-20 md:py-28"
    >
      <div className="wrap">
        <div className="grid items-center gap-14 lg:grid-cols-[11fr_9fr]">
          <div className="min-w-0">
            <h2>
              Book a call and we help you <em>cancel something this month.</em>
            </h2>
            <p className="muted mt-5 max-w-[480px] text-pretty">
              Traceway does the job of every tool on this receipt, as one
              MIT-licensed product on our cloud or your own server.
            </p>
            <a
              href={servicesPricing.bookingUrl}
              target="_blank"
              rel="noopener noreferrer"
              className="btn btn-accent mt-8"
            >
              Book a 30-minute call <ArrowRight className="h-4 w-4" />
            </a>
          </div>
          <div className="min-w-0">
            <V06Receipt />
          </div>
        </div>
      </div>
    </section>
  );
}
