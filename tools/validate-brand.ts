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
for (const key of ["icon", "splash"]) if (brand[key]) requireValue(await Bun.file(resolve(root, brand[key])).exists(), `Brand ${key} file does not exist`);
console.log(`Brand ${name}: ${applicationId}; features are selected by Gradle.`);
