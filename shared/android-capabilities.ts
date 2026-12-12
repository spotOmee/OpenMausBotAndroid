export const ANDROID_BROWSER_ENGINE_LABEL = "Android WebView";

export interface AndroidPermissionState {
  accessibility: boolean;
  screenCapture: boolean;
  overlay: boolean;
  microphone: boolean;
  notifications: boolean;
  batteryUnrestricted: boolean;
}

export interface AndroidRuntimeInfo {
  nodeVersion: string;
  prootAvailable: boolean;
  resvgAvailable: boolean;
  abi: string;
}

export interface AndroidHostStatus {
  platform: "android";
  permissions: AndroidPermissionState;
  runtime: AndroidRuntimeInfo;
  localControlReady: boolean;
  screenPreviewReady: boolean;
  browserPaneReady: boolean;
}

export function isAndroidPlatform(platform: string | undefined): boolean {
  return platform === "android";
}

export function defaultAndroidPermissions(): AndroidPermissionState {
  return {
    accessibility: false,
    screenCapture: false,
    overlay: false,
    microphone: false,
    notifications: false,
    batteryUnrestricted: false,
  };
}
