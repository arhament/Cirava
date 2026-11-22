// Creates the private Object Storage bucket for Cirava's nightly database dumps and a write-only upload link
// for the server (2026-11-22). Always Free includes 20 GB of Object Storage; a dump is ~200 KB.
//
//   node backup-bucket.mjs <file>   # writes CIRAVA_BACKUP_UPLOAD_URL=... to <file>; prints nothing secret
//
// The link (a pre-authenticated request) can only add objects to this bucket — it cannot list, read or
// delete them — so a compromised server cannot destroy the off-machine copies. It expires after three years;
// run this again then (it reuses the bucket and makes a new link).
import fs from "node:fs";
import common from "oci-common";
import objectstorage from "oci-objectstorage";

const out = process.argv[2];
if (!out) throw new Error("usage: node backup-bucket.mjs <output file>");
const BUCKET = "cirava-backups";
const auth = new common.ConfigFileAuthenticationDetailsProvider();
const compartmentId = auth.getTenantId();
const os = new objectstorage.ObjectStorageClient({ authenticationDetailsProvider: auth });
const namespaceName = (await os.getNamespace({})).value;

try {
  await os.getBucket({ namespaceName, bucketName: BUCKET });
} catch (e) {
  if (e.statusCode !== 404) throw e;
  await os.createBucket({
    namespaceName,
    createBucketDetails: { name: BUCKET, compartmentId, publicAccessType: objectstorage.models.CreateBucketDetails.PublicAccessType.NoPublicAccess, storageTier: objectstorage.models.CreateBucketDetails.StorageTier.Standard },
  });
  console.log(`created bucket ${BUCKET}`);
}

const expires = new Date(Date.now() + 3 * 365 * 24 * 3600 * 1000);
const par = (await os.createPreauthenticatedRequest({
  namespaceName, bucketName: BUCKET,
  createPreauthenticatedRequestDetails: {
    name: `cirava-server-upload-${new Date().toISOString().slice(0, 10)}`,
    accessType: objectstorage.models.CreatePreauthenticatedRequestDetails.AccessType.AnyObjectWrite,
    timeExpires: expires,
  },
})).preauthenticatedRequest;
const url = `https://objectstorage.${auth.getRegion().regionId}.oraclecloud.com${par.accessUri}`;
fs.writeFileSync(out, `CIRAVA_BACKUP_UPLOAD_URL=${url}\n`, { mode: 0o600 });
console.log(`upload link written to ${out}, expires ${expires.toISOString().slice(0, 10)}`);
