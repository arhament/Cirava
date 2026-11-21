// Lists what exists in the tenancy that launch-a1.mjs cares about: networks, subnets, instances.
import common from "oci-common";
import core from "oci-core";

const auth = new common.ConfigFileAuthenticationDetailsProvider();
const compartmentId = auth.getTenantId();
const net = new core.VirtualNetworkClient({ authenticationDetailsProvider: auth });
const compute = new core.ComputeClient({ authenticationDetailsProvider: auth });

const vcns = (await net.listVcns({ compartmentId })).items;
for (const v of vcns) {
  const subnets = (await net.listSubnets({ compartmentId, vcnId: v.id })).items;
  const gateways = (await net.listInternetGateways({ compartmentId, vcnId: v.id })).items;
  console.log(`vcn ${v.displayName} ${v.lifecycleState} igw=${gateways.length} subnets=${subnets.map((s) => `${s.displayName}${s.prohibitPublicIpOnVnic ? "(private)" : "(public)"}`).join(",")}`);
}
for (const i of (await compute.listInstances({ compartmentId })).items) {
  console.log(`instance ${i.displayName} ${i.shape} ${i.lifecycleState}`);
}
