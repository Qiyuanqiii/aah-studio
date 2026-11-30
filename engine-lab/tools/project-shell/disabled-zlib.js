// The upstream browser bundle still links optional compression commands to Node.
// None of them are enabled in Android, and no Node API is provided.
export const constants = Object.freeze({});
export function gunzipSync() {
  throw new Error("Compression is unavailable in the project shell.");
}
export const gzipSync = gunzipSync;
