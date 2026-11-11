import { resolve } from "node:path";
const [android, name, variant] = process.argv.slice(2);
const root = resolve(android);
const brand = await Bun.file(resolve(root, "branding", name + ".json")).json();
function requireValue(ok: unknown, message: string): asserts ok { if (!ok) throw new Error(message); }
requireValue(typeof brand.appName === "string" && brand.appName.trim(), "appName is required");
requireValue(typeof brand.applicationId === "string" && /^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+$/.test(brand.applicationId), "applicationId must be a valid Android package");
requireValue(/^#[a-fA-F0-9]{6}$/.test(brand.primaryColor), "primaryColor must be #RRGGBB");
const url = new URL(brand.defaultServerUrl);
requireValue(["http:", "https:"].includes(url.protocol) && !url.username && !url.password, "defaultServerUrl must be HTTP(S) without credentials");
requireValue(variant !== "ProdRelease" || url.protocol === "https:", "Release defaultServerUrl must use HTTPS");
const configPath = resolve(root, brand.googleServices ?? "app/google-services.json");
requireValue(await Bun.file(configPath).exists(), `Firebase Android configuration is missing at ${configPath}. Supply your own file; the sample is not usable.`);
const firebase = await Bun.file(configPath).json();
const applicationId = brand.applicationId + (variant === "DevDebug" ? ".dev" : "");
requireValue(firebase.client?.some((c: any) => c.client_info?.android_client_info?.package_name === applicationId), `Firebase config has no client for ${applicationId}`);
for (const key of ["iconBackground", "splashBackground"]) requireValue(brand[key] === undefined || /^#[a-fA-F0-9]{6}$/.test(brand[key]), `${key} must be #RRGGBB`);
// PNG signature, then the IHDR chunk's big-endian width and height.
async function png(key: string) {
  const file = Bun.file(resolve(root, brand[key]));
  requireValue(await file.exists(), `Brand ${key} file does not exist`);
  const head = new DataView(await file.slice(0, 24).arrayBuffer());
  requireValue(head.byteLength === 24 && head.getUint32(0) === 0x89504e47 && head.getUint32(12) === 0x49484452, `Brand ${key} must be a PNG image`);
  return { width: head.getUint32(16), height: head.getUint32(20) };
}
if (brand.icon) {
  const { width, height } = await png("icon");
  requireValue(width === height && width >= 512, "Brand icon must be a square PNG of at least 512x512 pixels");
}
if (brand.splash) {
  const { width, height } = await png("splash");
  requireValue(Math.min(width, height) >= 256, "Brand splash must be a PNG at least 256 pixels on its shorter side");
}
console.log(`Brand ${name}: ${applicationId}; features are selected by Gradle.`);
