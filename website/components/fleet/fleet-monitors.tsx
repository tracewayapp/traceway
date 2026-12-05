import { fleetSection } from "@/components/fleet/fleet-content";
import { FleetSectionRow, MonitorsCollage } from "@/components/fleet/fleet-parts";

// The page's one collage sits in this row's media column.
export function FleetMonitors() {
  return <FleetSectionRow section={fleetSection("monitors")} media={<MonitorsCollage />} />;
}
