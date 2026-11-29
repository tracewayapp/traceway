import Link from "next/link";
import AgentSkillsCallout from "./AgentSkillsCallout";

export default function SetupSkillBanner({ stack }) {
  return (
    <AgentSkillsCallout>
      A coding agent can do this setup for you. Install the Traceway skills and
      run <code>/traceway-setup</code>: it adds OpenTelemetry to your {stack}{" "}
      service and checks that data arrives.{" "}
      <Link href="/learn/setup-skill">How the setup skill works</Link>
    </AgentSkillsCallout>
  );
}
