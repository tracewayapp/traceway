import { fleetSection } from "@/components/fleet/fleet-content";
import { CROP, CROP_ALT, FLEET_IMG, FleetSectionRow, Shot } from "@/components/fleet/fleet-parts";

export function FleetServers() {
  return (
    <FleetSectionRow
      section={fleetSection("servers")}
      className="pt-20 pb-12 md:pt-28 md:pb-14"
      media={<Shot img={FLEET_IMG.servers} box={CROP.serversWide} alt={CROP_ALT.serversWide} />}
    />
  );
}
