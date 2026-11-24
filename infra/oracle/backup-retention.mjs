// Deletes off-machine dumps after 30 days (2026-11-24), so a person who deletes their account is gone from the
// backups too, as the privacy policy says. Applied on the owner's yes, 2026-11-24: it grants Object Storage the right to delete
// objects in this one bucket and deletes old dumps. Free. If backups ever stopped, the last copies would age out
// after 30 days; monitor.sh emails when the newest is 33 hours old.
//
//   node backup-retention.mjs            # says what is set now and what it would do
//   node backup-retention.mjs --apply    # sets it
//
// Dumps on the server itself are limited to 14 by scripts/backup.sh.
import common from "oci-common";
import objectstorage from "oci-objectstorage";
import identity from "oci-identity";

const BUCKET = "cirava-backups", DAYS = 30, POLICY = "cirava-backup-retention";
const apply = process.argv.includes("--apply");
const auth = new common.ConfigFileAuthenticationDetailsProvider();
const region = auth.getRegion().regionId, compartmentId = auth.getTenantId();
const os = new objectstorage.ObjectStorageClient({ authenticationDetailsProvider: auth });
const id = new identity.IdentityClient({ authenticationDetailsProvider: auth });
const namespaceName = (await os.getNamespace({})).value;

let current = null;
try { current = (await os.getObjectLifecyclePolicy({ namespaceName, bucketName: BUCKET })).objectLifecyclePolicy.items; }
catch (e) { if (e.statusCode !== 404) throw e; }
console.log("retention rule now:", current ? current.map((r) => `${r.action} after ${r.timeAmount} ${r.timeUnit}`).join(", ") : "none (kept for ever)");
const statement = `Allow service objectstorage-${region} to manage object-family in tenancy where target.bucket.name='${BUCKET}'`;
const policies = (await id.listPolicies({ compartmentId })).items;
const existing = policies.find((p) => p.name === POLICY);
console.log("permission for Object Storage to delete:", existing ? "present" : "absent");
if (!apply) { console.log(`would allow: ${statement}\nwould set: delete objects named cirava-*.dump after ${DAYS} days`); process.exit(0); }

if (!existing) {
  await id.createPolicy({ createPolicyDetails: { compartmentId, name: POLICY, description: "Object Storage deletes Cirava's old database dumps", statements: [statement] } });
  console.log("permission created; waiting for it to take effect");
  await new Promise((r) => setTimeout(r, 30_000));
}
await os.putObjectLifecyclePolicy({
  namespaceName, bucketName: BUCKET,
  putObjectLifecyclePolicyDetails: {
    items: [{ name: "delete-old-dumps", action: "DELETE", timeAmount: DAYS, timeUnit: "DAYS", isEnabled: true, target: "objects", objectNameFilter: { inclusionPrefixes: ["cirava-"] } }],
  },
});
console.log(`set: dumps are deleted after ${DAYS} days`);
