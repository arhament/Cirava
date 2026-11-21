// Creates an Always Free AMD micro machine (VM.Standard.E2.1.Micro: 1/8 OCPU, 1 GB) on the network
// launch-a1.mjs made — a stopgap while Mumbai has no ARM capacity (2026-11-22). Run launch-a1.mjs once first.
import fs from "node:fs";
import common from "oci-common";
import core from "oci-core";
import identity from "oci-identity";

const SSH_PUBLIC_KEY = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIBfSW6+iiCz9M5RLK3Q46h+zhKwN6Q+31/gR5jxpU5R8 cirava-server";
const SHAPE = "VM.Standard.E2.1.Micro";

const auth = new common.ConfigFileAuthenticationDetailsProvider();
const compartmentId = auth.getTenantId();
const net = new core.VirtualNetworkClient({ authenticationDetailsProvider: auth });
const compute = new core.ComputeClient({ authenticationDetailsProvider: auth });
const ids = new identity.IdentityClient({ authenticationDetailsProvider: auth });
const log = (m) => console.log(`${new Date().toISOString()} ${m}`);
const sleep = (s) => new Promise((r) => setTimeout(r, s * 1000));

const vcn = (await net.listVcns({ compartmentId, displayName: "cirava-vcn" })).items.find((v) => v.lifecycleState === "AVAILABLE");
if (!vcn) throw new Error("no cirava-vcn: run launch-a1.mjs first");
const subnet = (await net.listSubnets({ compartmentId, vcnId: vcn.id })).items.find((s) => s.lifecycleState === "AVAILABLE");
let instance = (await compute.listInstances({ compartmentId, displayName: "cirava-micro" })).items.find((i) => !["TERMINATED", "TERMINATING"].includes(i.lifecycleState));
if (!instance) {
  const availabilityDomain = (await ids.listAvailabilityDomains({ compartmentId })).items[0].name;
  const image = (await compute.listImages({
    compartmentId, operatingSystem: "Canonical Ubuntu", operatingSystemVersion: "24.04", shape: SHAPE,
    sortBy: "TIMECREATED", sortOrder: "DESC", limit: 1,
  })).items[0];
  log(`image ${image.displayName}`);
  instance = (await compute.launchInstance({
    launchInstanceDetails: {
      compartmentId, availabilityDomain, displayName: "cirava-micro", shape: SHAPE,
      sourceDetails: { sourceType: "image", imageId: image.id, bootVolumeSizeInGBs: 50 },
      createVnicDetails: { subnetId: subnet.id, assignPublicIp: true, displayName: "cirava-micro" },
      metadata: { ssh_authorized_keys: SSH_PUBLIC_KEY },
    },
  })).instance;
}
while (instance.lifecycleState !== "RUNNING") {
  log(instance.lifecycleState);
  await sleep(10);
  instance = (await compute.getInstance({ instanceId: instance.id })).instance;
}
const attachment = (await compute.listVnicAttachments({ compartmentId, instanceId: instance.id })).items[0];
const vnic = (await net.getVnic({ vnicId: attachment.vnicId })).vnic;
fs.writeFileSync(new URL("./state-micro.json", import.meta.url), JSON.stringify({ instanceId: instance.id, publicIp: vnic.publicIp }, null, 2));
log(`RUNNING ${SHAPE}, public IP ${vnic.publicIp}`);
