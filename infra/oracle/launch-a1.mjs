// Creates Cirava's Always Free server in Oracle Cloud (2026-11-22), retrying until Oracle has room.
//
//   node launch-a1.mjs            # reads ~/.oci/config (API key); runs until the machine exists
//
// Free ARM (VM.Standard.A1.Flex) capacity in a one-domain region like Mumbai is often exhausted, and the
// console only answers "Out of host capacity". This asks again every few minutes: 2 OCPU / 12 GB first,
// then 1 OCPU / 6 GB (both inside the Always Free 4 OCPU / 24 GB). Network pieces are created once and
// reused, so re-running is safe. Ports opened: SSH, and the TURN relay (3478, 49160-49200); HTTPS goes
// through Tailscale Funnel, so 80/443 stay closed. The result lands in state.json (git-ignored).
import fs from "node:fs";
import common from "oci-common";
import core from "oci-core";
import identity from "oci-identity";

const SSH_PUBLIC_KEY = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIBfSW6+iiCz9M5RLK3Q46h+zhKwN6Q+31/gR5jxpU5R8 cirava-server";
const SHAPES = [{ ocpus: 2, memoryInGBs: 12 }, { ocpus: 1, memoryInGBs: 6 }];
const RETRY_SECONDS = Number(process.env.RETRY_SECONDS ?? 150);

const auth = new common.ConfigFileAuthenticationDetailsProvider();
const compartmentId = auth.getTenantId();
const net = new core.VirtualNetworkClient({ authenticationDetailsProvider: auth });
const compute = new core.ComputeClient({ authenticationDetailsProvider: auth });
const ids = new identity.IdentityClient({ authenticationDetailsProvider: auth });
const log = (m) => console.log(`${new Date().toISOString()} ${m}`);
const sleep = (s) => new Promise((r) => setTimeout(r, s * 1000));

async function network() {
  let vcn = (await net.listVcns({ compartmentId, displayName: "cirava-vcn" })).items.find((v) => v.lifecycleState === "AVAILABLE");
  if (!vcn) {
    log("creating network");
    vcn = (await net.createVcn({ createVcnDetails: { compartmentId, cidrBlocks: ["10.0.0.0/16"], displayName: "cirava-vcn", dnsLabel: "cirava" } })).vcn;
    await sleep(10);
  }
  let igw = (await net.listInternetGateways({ compartmentId, vcnId: vcn.id })).items[0];
  if (!igw) igw = (await net.createInternetGateway({ createInternetGatewayDetails: { compartmentId, vcnId: vcn.id, isEnabled: true, displayName: "cirava-igw" } })).internetGateway;
  await net.updateRouteTable({
    rtId: vcn.defaultRouteTableId,
    updateRouteTableDetails: { routeRules: [{ destination: "0.0.0.0/0", destinationType: core.models.RouteRule.DestinationType.CidrBlock, networkEntityId: igw.id }] },
  });
  const tcp = (min, max = min) => ({ source: "0.0.0.0/0", protocol: "6", tcpOptions: { destinationPortRange: { min, max } } });
  const udp = (min, max = min) => ({ source: "0.0.0.0/0", protocol: "17", udpOptions: { destinationPortRange: { min, max } } });
  await net.updateSecurityList({
    securityListId: vcn.defaultSecurityListId,
    updateSecurityListDetails: {
      ingressSecurityRules: [
        tcp(22), tcp(3478), udp(3478), udp(49160, 49200),
        { source: "0.0.0.0/0", protocol: "1", icmpOptions: { type: 3, code: 4 } },
        { source: "10.0.0.0/16", protocol: "1", icmpOptions: { type: 3 } },
      ],
    },
  });
  let subnet = (await net.listSubnets({ compartmentId, vcnId: vcn.id })).items.find((s) => s.lifecycleState === "AVAILABLE");
  if (!subnet) {
    subnet = (await net.createSubnet({ createSubnetDetails: { compartmentId, vcnId: vcn.id, cidrBlock: "10.0.0.0/24", displayName: "cirava-subnet", dnsLabel: "pub" } })).subnet;
    await sleep(10);
  }
  return subnet.id;
}

async function launch(subnetId, imageId, availabilityDomain, shapeConfig) {
  return (await compute.launchInstance({
    launchInstanceDetails: {
      compartmentId, availabilityDomain, displayName: "cirava", shape: "VM.Standard.A1.Flex", shapeConfig,
      sourceDetails: { sourceType: "image", imageId, bootVolumeSizeInGBs: 50 },
      createVnicDetails: { subnetId, assignPublicIp: true, displayName: "cirava" },
      metadata: { ssh_authorized_keys: SSH_PUBLIC_KEY },
    },
  })).instance;
}

const existing = (await compute.listInstances({ compartmentId, displayName: "cirava" })).items.find((i) => !["TERMINATED", "TERMINATING"].includes(i.lifecycleState));
let instance = existing;
if (!instance) {
  const subnetId = await network();
  const availabilityDomain = (await ids.listAvailabilityDomains({ compartmentId })).items[0].name;
  const image = (await compute.listImages({
    compartmentId, operatingSystem: "Canonical Ubuntu", operatingSystemVersion: "24.04", shape: "VM.Standard.A1.Flex",
    sortBy: "TIMECREATED", sortOrder: "DESC", limit: 1,
  })).items[0];
  log(`image ${image.displayName}; asking for a machine every ${RETRY_SECONDS}s`);
  // Oracle throttles launch requests (429) when two arrive back to back, which silently skipped the smaller
  // shape on every round of the first run (2026-11-22): space the shapes out and back off on 429.
  for (let attempt = 1; !instance; attempt++) {
    let throttled = false;
    for (const [i, shape] of SHAPES.entries()) {
      if (i > 0) await sleep(30);
      try {
        instance = await launch(subnetId, image.id, availabilityDomain, shape);
        log(`attempt ${attempt}: got ${shape.ocpus} OCPU / ${shape.memoryInGBs} GB`);
        break;
      } catch (e) {
        const msg = `${e.statusCode ?? ""} ${e.serviceCode ?? ""} ${e.message ?? e}`;
        if (/capacity/i.test(msg)) { log(`attempt ${attempt}: ${shape.ocpus} OCPU out of capacity`); continue; }
        if (e.statusCode === 429) { log(`attempt ${attempt}: throttled at ${shape.ocpus} OCPU`); throttled = true; break; }
        throw e;
      }
    }
    if (!instance) await sleep(RETRY_SECONDS + (throttled ? 120 : 0) + Math.floor(Math.random() * 30));
  }
}

while (instance.lifecycleState !== "RUNNING") {
  await sleep(10);
  instance = (await compute.getInstance({ instanceId: instance.id })).instance;
}
const attachment = (await compute.listVnicAttachments({ compartmentId, instanceId: instance.id })).items[0];
const vnic = (await net.getVnic({ vnicId: attachment.vnicId })).vnic;
const state = { instanceId: instance.id, shape: instance.shapeConfig, publicIp: vnic.publicIp, createdAt: new Date().toISOString() };
fs.writeFileSync(new URL("./state.json", import.meta.url), JSON.stringify(state, null, 2));
log(`RUNNING: ${instance.shapeConfig.ocpus} OCPU / ${instance.shapeConfig.memoryInGBs} GB, public IP ${vnic.publicIp}`);
