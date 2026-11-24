// Lists the off-machine database dumps and downloads one, for a restore or a restore drill (2026-11-24).
// The server cannot do this: its link to the bucket can only add objects. This uses the owner's OCI API key.
//
//   node fetch-backup.mjs                      # list what is in the bucket, newest first
//   node fetch-backup.mjs latest <file>        # download the newest dump that is not empty
//   node fetch-backup.mjs <object name> <file>
//
// The file holds everyone's data. Keep it private and delete it when the restore is done.
import fs from "node:fs";
import { pipeline } from "node:stream/promises";
import { Readable } from "node:stream";
import crypto from "node:crypto";
import common from "oci-common";
import objectstorage from "oci-objectstorage";

const BUCKET = "cirava-backups";
const auth = new common.ConfigFileAuthenticationDetailsProvider();
const os = new objectstorage.ObjectStorageClient({ authenticationDetailsProvider: auth });
const namespaceName = (await os.getNamespace({})).value;
const objects = (await os.listObjects({ namespaceName, bucketName: BUCKET, fields: "name,size,md5" })).listObjects.objects
  .sort((a, b) => b.name.localeCompare(a.name));

const [which, out] = process.argv.slice(2);
if (!which) {
  for (const o of objects) console.log(`${o.name}  ${o.size} bytes${o.size === 0 ? "  EMPTY - not a backup" : ""}`);
} else {
  const object = which === "latest" ? objects.find((o) => o.size > 0) : objects.find((o) => o.name === which);
  if (!object || !out) throw new Error(`no such dump, or no output file given (${which})`);
  const res = await os.getObject({ namespaceName, bucketName: BUCKET, objectName: object.name });
  const body = res.value instanceof Readable ? res.value : Readable.fromWeb(res.value);
  await pipeline(body, fs.createWriteStream(out, { mode: 0o600 }));
  const bytes = fs.readFileSync(out);
  const md5 = crypto.createHash("md5").update(bytes).digest("base64");
  if (bytes.length !== object.size || md5 !== object.md5) throw new Error("the download does not match the stored checksum");
  console.log(`${object.name}: ${bytes.length} bytes, checksum matches, sha256 ${crypto.createHash("sha256").update(bytes).digest("hex")}`);
}
