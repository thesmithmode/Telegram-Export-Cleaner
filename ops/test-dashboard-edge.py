"""Check production IPAM and boot disposable endpoints in reverse order in CI."""
import json
import os
from pathlib import Path
import subprocess
import unittest
import uuid

COMPOSE = Path(__file__).resolve().parents[1] / "docker-compose.prod.yml"
EDGE = "dashboard-edge"


def render(**overrides):
    result = subprocess.run(
        ["docker", "compose", "--env-file", "/dev/null", "-f", str(COMPOSE),
         "config", "--format", "json"],
        env=os.environ | {"IMAGE_TAG": "ci", "TEC_DASHBOARD_EDGE_SUBNET": "",
                          "TEC_DASHBOARD_EDGE_PROXY_IP": "", "TEC_DASHBOARD_EDGE_BOT_IP": ""}
        | overrides, check=True, stdout=subprocess.PIPE, text=True, timeout=30)
    return json.loads(result.stdout)


class DashboardEdgeTests(unittest.TestCase):
    def check_edge(self, config, subnet, proxy, bot):
        network = config["networks"][EDGE]
        self.assertTrue(network["internal"])
        self.assertEqual(network["ipam"]["config"][0]["subnet"], subnet)
        services = config["services"]
        addresses = {name: (service["networks"][EDGE] or {}).get("ipv4_address")
                     for name, service in services.items() if EDGE in service["networks"]}
        self.assertEqual(addresses, {"traefik": proxy, "java-bot": bot})
        self.assertEqual(services["java-bot"]["environment"]["TEC_TRUSTED_EDGE_IP"], proxy)
        self.assertIn("internal", services["java-bot"]["networks"])
        return addresses

    def test_static_addresses(self):
        self.check_edge(render(), "192.168.252.0/29", "192.168.252.2", "192.168.252.3")
        custom = render(TEC_DASHBOARD_EDGE_SUBNET="10.77.0.0/29",
                        TEC_DASHBOARD_EDGE_PROXY_IP="10.77.0.4",
                        TEC_DASHBOARD_EDGE_BOT_IP="10.77.0.5")
        self.check_edge(custom, "10.77.0.0/29", "10.77.0.4", "10.77.0.5")

    def test_bot_can_start_before_proxy(self):
        config = render()
        subnet = config["networks"][EDGE]["ipam"]["config"][0]["subnet"]
        network = "tec-test-" + uuid.uuid4().hex
        subprocess.run(["docker", "network", "create", "--internal", "--subnet", subnet,
                        network], check=True)
        self.addCleanup(subprocess.run, ["docker", "network", "rm", network], check=True)
        for service in ("java-bot", "traefik"):
            endpoint = config["services"][service]["networks"][EDGE] or {}
            name = network + "-" + service
            self.addCleanup(subprocess.run, ["docker", "rm", "-f", name], check=False)
            subprocess.run(["docker", "run", "-d", "--name", name, "--network", network,
                            "--ip", endpoint["ipv4_address"], "busybox:1.37.0", "sleep", "180"],
                           check=True)
        peers = json.loads(subprocess.check_output(["docker", "network", "inspect", network]))[0]
        self.assertEqual({peer["IPv4Address"] for peer in peers["Containers"].values()},
                         {"192.168.252.2/29", "192.168.252.3/29"})


if __name__ == "__main__":
    unittest.main()
