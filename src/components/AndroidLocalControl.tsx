import { useCallback, useEffect, useState } from "react";
import { AlertTriangle, Check, Eye, Hand, Loader2, ShieldCheck, Smartphone } from "lucide-react";
import type { AndroidHostStatus } from "../../shared/android-capabilities";
import { cn } from "@/lib/cn";
import { t } from "@/lib/i18n";
import { pageOnRemoteServer } from "@/lib/local-computer";
import { useDesktopCapabilities } from "./DesktopCapabilities";

export function AndroidLocalControl() {
  const { capabilities } = useDesktopCapabilities();
  const [status, setStatus] = useState<AndroidHostStatus | null>(null);
  const [busy, setBusy] = useState(false);

  const refresh = useCallback(async () => {
    const bridge = window.ogb?.androidHost;
    if (!bridge) return;
    try {
      setStatus(await bridge.status());
    } catch {
    }
  }, []);

  useEffect(() => {
    if (capabilities.host.platform !== "android" || pageOnRemoteServer(capabilities)) return;
    void refresh();
    const timer = setInterval(() => void refresh(), 3_000);
    return () => clearInterval(timer);
  }, [capabilities, refresh]);

  if (capabilities.host.platform !== "android" || pageOnRemoteServer(capabilities)) return null;

  const perms = status?.permissions;
  const ready = Boolean(capabilities.localComputer.available || status?.localControlReady);
  const bridge = window.ogb?.androidHost;

  const trigger = async (action: () => Promise<unknown> | undefined) => {
    setBusy(true);
    try {
      await action();
      await refresh();
    } finally {
      setBusy(false);
    }
  };

  return (
    <section className="mt-4 rounded-xl bg-card p-4" aria-labelledby="android-local-control-title">
      <div className="flex items-start justify-between gap-3">
        <div>
          <div id="android-local-control-title" className="flex items-center gap-2 text-[15px] font-medium text-ink">
            <Smartphone size={16} className={ready ? "text-success" : "text-ink-secondary"} />
            {t("computer.android.title")}
          </div>
          <div className="mt-1 text-[12px] leading-relaxed text-ink-secondary">
            {t("computer.android.subtitle")}
          </div>
        </div>
        <span className={cn("shrink-0 rounded-full px-2 py-1 text-[10px] font-medium", ready ? "bg-success/10 text-success" : "bg-warning/10 text-warning")}>
          {ready ? t("computer.android.ready") : t("computer.android.setupNeeded")}
        </span>
      </div>

      <div className="mt-3 space-y-2 text-[12px]">
        <div className="flex items-center justify-between gap-2 rounded-lg bg-inset px-3 py-2">
          <div className="flex min-w-0 items-center gap-2">
            {perms?.accessibility ? <Check size={14} className="shrink-0 text-success" /> : <Hand size={14} className="shrink-0 text-warning" />}
            <span className="truncate text-ink">{t("computer.android.accessibility")}</span>
          </div>
          <button type="button" disabled={busy} onClick={() => void trigger(() => bridge?.openAccessibilitySettings())}
            className="shrink-0 rounded-md bg-raised px-2.5 py-1 touch:min-h-10 touch:px-3.5 text-[12px] font-medium text-ink hover:bg-raised-hover disabled:opacity-50">
            {perms?.accessibility ? t("computer.android.enabled") : t("computer.android.enable")}
          </button>
        </div>

        <div className="flex items-center justify-between gap-2 rounded-lg bg-inset px-3 py-2">
          <div className="flex min-w-0 items-center gap-2">
            {perms?.screenCapture ? <Check size={14} className="shrink-0 text-success" /> : <Eye size={14} className="shrink-0 text-warning" />}
            <span className="truncate text-ink">{t("computer.android.screenCapture")}</span>
          </div>
          <button type="button" disabled={busy} onClick={() => void trigger(() => bridge?.requestScreenCapture())}
            className="shrink-0 rounded-md bg-raised px-2.5 py-1 touch:min-h-10 touch:px-3.5 text-[12px] font-medium text-ink hover:bg-raised-hover disabled:opacity-50">
            {perms?.screenCapture ? t("computer.android.enabled") : t("computer.android.grant")}
          </button>
        </div>

        <div className="flex items-center justify-between gap-2 rounded-lg bg-inset px-3 py-2">
          <div className="flex min-w-0 items-center gap-2">
            {perms?.overlay ? <Check size={14} className="shrink-0 text-success" /> : <AlertTriangle size={14} className="shrink-0 text-ink-secondary" />}
            <span className="truncate text-ink">{t("computer.android.overlay")}</span>
          </div>
          <button type="button" disabled={busy} onClick={() => void trigger(() => bridge?.openOverlaySettings())}
            className="shrink-0 rounded-md bg-raised px-2.5 py-1 touch:min-h-10 touch:px-3.5 text-[12px] font-medium text-ink hover:bg-raised-hover disabled:opacity-50">
            {perms?.overlay ? t("computer.android.enabled") : t("computer.android.enable")}
          </button>
        </div>

        <div className="flex items-center justify-between gap-2 rounded-lg bg-inset px-3 py-2">
          <div className="flex min-w-0 items-center gap-2">
            {perms?.batteryUnrestricted ? <Check size={14} className="shrink-0 text-success" /> : <ShieldCheck size={14} className="shrink-0 text-ink-secondary" />}
            <span className="truncate text-ink">{t("computer.android.keepAlive")}</span>
          </div>
          <button type="button" disabled={busy} onClick={() => void trigger(() => bridge?.openBatterySettings())}
            className="shrink-0 rounded-md bg-raised px-2.5 py-1 touch:min-h-10 touch:px-3.5 text-[12px] font-medium text-ink hover:bg-raised-hover disabled:opacity-50">
            {perms?.batteryUnrestricted ? t("computer.android.enabled") : t("computer.android.configure")}
          </button>
        </div>
      </div>

      {status?.runtime && (
        <div className="mt-3 flex flex-wrap items-center gap-2 text-[11px] text-ink-secondary">
          <span>Node {status.runtime.nodeVersion}</span>
          <span>·</span>
          <span>{status.runtime.abi}</span>
          {status.runtime.prootAvailable && <><span>·</span><span>PRoot ready</span></>}
          {busy && <Loader2 size={12} className="animate-spin" />}
        </div>
      )}
    </section>
  );
}
