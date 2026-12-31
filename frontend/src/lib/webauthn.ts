import { api, jsonBody } from "./api";

function toBuffer(b64url: string): ArrayBuffer {
  const pad = "=".repeat((4 - (b64url.length % 4)) % 4);
  const bin = atob((b64url + pad).replace(/-/g, "+").replace(/_/g, "/"));
  return Uint8Array.from(bin, (c) => c.charCodeAt(0)).buffer;
}

function toB64url(buf: ArrayBuffer): string {
  const bin = String.fromCharCode(...new Uint8Array(buf));
  return btoa(bin).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

const decodeIds = (list?: { id: string }[]) => list?.map((c) => ({ ...c, id: toBuffer(c.id) }));

async function options(url: string) {
  const res = await api(url, { method: "POST" });
  if (!res.ok) throw new Error("No biometrics registered");
  return JSON.parse((await res.json()).options);
}

const verify = async (url: string, credential: unknown) =>
  (await api(url, jsonBody("POST", { credential }))).ok;

export async function registerBiometrics(): Promise<boolean> {
  const publicKey = await options("/api/auth/webauthn/register/options");
  publicKey.challenge = toBuffer(publicKey.challenge);
  publicKey.user.id = toBuffer(publicKey.user.id);
  publicKey.excludeCredentials = decodeIds(publicKey.excludeCredentials);
  const cred = (await navigator.credentials.create({ publicKey })) as PublicKeyCredential;
  const response = cred.response as AuthenticatorAttestationResponse;
  return verify("/api/auth/webauthn/register/verify", {
    id: cred.id,
    rawId: toB64url(cred.rawId),
    type: cred.type,
    response: {
      attestationObject: toB64url(response.attestationObject),
      clientDataJSON: toB64url(response.clientDataJSON),
    },
  });
}

export async function unlockWithBiometrics(): Promise<boolean> {
  const publicKey = await options("/api/auth/webauthn/unlock/options");
  publicKey.challenge = toBuffer(publicKey.challenge);
  publicKey.allowCredentials = decodeIds(publicKey.allowCredentials);
  const cred = (await navigator.credentials.get({ publicKey })) as PublicKeyCredential;
  const response = cred.response as AuthenticatorAssertionResponse;
  return verify("/api/auth/webauthn/unlock/verify", {
    id: cred.id,
    rawId: toB64url(cred.rawId),
    type: cred.type,
    response: {
      authenticatorData: toB64url(response.authenticatorData),
      clientDataJSON: toB64url(response.clientDataJSON),
      signature: toB64url(response.signature),
      userHandle: response.userHandle ? toB64url(response.userHandle) : null,
    },
  });
}
