import { HandoverMode } from "../shared/handover-mode";
import { ChangeDetectionStrategy, Component, inject } from "@angular/core";
import { FormControl, FormGroup } from "@angular/forms";
import { AbstractModal } from "src/app/shared/components/modal/abstractModal";
import { OeImageComponent } from "src/app/shared/components/oe-img/oe-img";
import { UserService } from "src/app/shared/service/user.service";
import { ChannelAddress, CurrentData, EdgeConfig } from "src/app/shared/shared";
import { AssertionUtils } from "src/app/shared/utils/assertions/assertions.utils";
import { EvseChargepoint } from "../shared/evse-chargepoint";
import { ControllerEvseSingleShared } from "../shared/shared";
import { EvsePayloadFactory } from "./schedule/task/payloads/evse-payloads";

@Component({
    selector: "oe-controller-evse-single-home",
    templateUrl: "./home.html",
    styleUrls: ["./home.scss"],
    standalone: false,
    changeDetection: ChangeDetectionStrategy.Eager,
    styles: [
        `
            .oe-modal-buttons-text-size {
                form ion-segment ion-segment-button ion-label {
                    white-space: pre-wrap;
                    font-size: x-small !important;
                }
            }
        `,
    ],
})
export class ModalComponent extends AbstractModal {
    protected payloadFactory: EvsePayloadFactory | null = null;
    protected showNewFooter: boolean = true;
    protected label: string | null = null;
    protected chargePointComponent: EdgeConfig.Component | null = null;

    protected img: OeImageComponent["img"] | null = null;

    protected readonly CONVERT_TO_MODE_LABEL = ControllerEvseSingleShared.CONVERT_TO_MODE_LABEL(this.translate);
    protected readonly CONVERT_TO_STATE_MACHINE_LABEL = ControllerEvseSingleShared.CONVERT_TO_STATE_MACHINE_LABEL(
        this.translate,
    );
    protected readonly CONVERT_TO_ACTUAL_MODE_LABEL = ControllerEvseSingleShared.CONVERT_TO_ACTUAL_MODE_LABEL(
        this.translate,
    );
    protected readonly CONVERT_TO_PHASE_SWITCH_LABEL = ControllerEvseSingleShared.CONVERT_TO_PHASE_SWITCH_LABEL(
        this.translate,
    );
    protected readonly CONVERT_TO_ENERGY_LIMIT_LABEL = ControllerEvseSingleShared.CONVERT_TO_ENERGY_LIMIT_LABEL();
    protected oneTasks: OneTaskVM[] = [];

    private readonly userService = inject(UserService);

    protected handover: EdgeConfig.Component | null = null;
    protected savingMode = false;

    protected tibberComponent: EdgeConfig.Component | null = null;
    protected vehicleSoc: number | null = null;
    protected vehicleSmartCharging: boolean | null = null;

    protected asBoolean(value: unknown): boolean | null {
        if (value === true || value === 1 || value === "1"
                || value === "true") {
            return true;
        }
        if (value === false || value === 0 || value === "0"
                || value === "false") {
            return false;
        }
        return null;
    }

    protected get localModes() {
        return this.modes.filter(
            m => m.value !== "HYBRID" && m.value !== "TIBBER");
    }

    protected get externalModes() {
        return this.modes.filter(
            m => m.value === "HYBRID" || m.value === "TIBBER");
    }

    protected evseCluster: EdgeConfig.Component | null = null;
    protected useTouBudget = false;
    protected batteryPrioritySoc = 95;

    protected budgetEssId: string | null = null;
    protected budgetEssCapacity: number | null = null;

    protected get batteryReserveKwh(): number | null {
        if (this.budgetEssCapacity === null) {
            return null;
        }
        return this.budgetEssCapacity
            * (100 - this.batteryPrioritySoc) / 100000;
    }

    protected get activePvBudget(): number | null {
        const active = this.asBoolean(
            this.budgetLive["TouBudgetActive"]);

        if (active === true) {
            const valid = this.asBoolean(
                this.budgetLive["TouBudgetValid"]);

            if (valid === false) {
                return 0;
            }
            if (valid !== true) {
                return null;
            }

            return this.budgetLive["TouExcessPower"] ?? null;
        }

        if (active === false) {
            return this.budgetLive["NativeExcessPower"] ?? null;
        }

        return null;
    }

    protected formatPower(value: unknown): string {
        if (value == null || value === "") {
            return "–";
        }

        const power = Number(value);

        if (!Number.isFinite(power)) {
            return "–";
        }

        return Math.abs(power) >= 1000
            ? (power / 1000).toLocaleString(undefined, {
                minimumFractionDigits: 1,
                maximumFractionDigits: 2,
            }) + " kW"
            : Math.round(power) + " W";
    }

    protected zaptecCloudExpanded = false;
    protected zaptecLive: Record<string, any> = {};

    protected readonly zaptecPhases = ["L1", "L2", "L3"];

    protected readonly zaptecCounters = [
        { channel: "ServiceBusReceivedMessages", label: "AMQP_MESSAGES" },
        { channel: "RestGetCount", label: "REST_GET" },
        { channel: "RestPostCount", label: "REST_POST" },
        { channel: "RestAuthCount", label: "REST_AUTH" },
        { channel: "ServiceBusRejectedMessages", label: "REJECTED" },
        { channel: "RestErrorCount", label: "REST_ERRORS" },
    ];

    private readonly zaptecChannels = [
        "TelemetryMode",
        "ServiceBusConnected",
        "ServiceBusSynchronized",
        "ServiceBusConnectionGeneration",
        "ServiceBusReceivedMessages",
        "ServiceBusRejectedMessages",
        "RestGetCount",
        "RestPostCount",
        "RestAuthCount",
        "RestErrorCount",
        "LastChargerSnapshotAge",
        "LastInstallationSnapshotAge",
        "LastServiceBusMessageAge",
        "RestCommunicationHealthy",
        "ChargerState",
        "ChargePower",
        "CurrentL1", "CurrentL2", "CurrentL3",
        "VoltageL1", "VoltageL2", "VoltageL3",
        "AssignedCurrent",
        "MaxChargeCurrent",
        "InstallationAvailableCurrent",
        "InstallationMaxCurrent",
        "InstallationAvailableCurrentL1",
        "InstallationAvailableCurrentL2",
        "InstallationAvailableCurrentL3",
        "PhaseMode",
        "FinalStopActive",
        "PhaseSwitchPending",
        "PhaseSwitchFailed",
        "ResumeFailed",
        "TemperatureMax",
        "WarningMask",
        "WarningCodes",
        "WarningCount",
        "WarningsActive",
        "WarningsKnown",
        "NotificationMask",
        "MidFaultFlags",
        "CloudConnectionStatus",
    ];

    protected get isZaptec(): boolean {
        return this.chargePointComponent?.factoryId
            === "Evse.ChargePoint.Zaptec";
    }

    protected get zaptecStatus(): {
        label: string;
        color: string;
        icon: string;
    } {
        const mode = this.zaptecLive["TelemetryMode"];

        if (this.asBoolean(
                this.zaptecLive["RestCommunicationHealthy"]) === false) {
            return {
                label: "UNHEALTHY",
                color: "danger",
                icon: "alert-circle-outline",
            };
        }

        switch (mode) {
            case "AMQP_ACTIVE":
                if (this.asBoolean(
                        this.zaptecLive["ServiceBusConnected"]) === true
                        && this.asBoolean(
                            this.zaptecLive["ServiceBusSynchronized"]) === true) {
                    return {
                        label: "AMQP_ACTIVE",
                        color: "success",
                        icon: "checkmark-circle-outline",
                    };
                }
                return {
                    label: "SYNCHRONIZING",
                    color: "warning",
                    icon: "sync-outline",
                };

            case "SYNCHRONIZING":
                return {
                    label: "SYNCHRONIZING",
                    color: "warning",
                    icon: "sync-outline",
                };

            case "REST_FALLBACK":
                return {
                    label: "REST_FALLBACK",
                    color: "warning",
                    icon: "swap-horizontal-outline",
                };

            case "REST_ONLY":
                return {
                    label: "REST_ONLY",
                    color: "medium",
                    icon: "cloud-outline",
                };

            default:
                return {
                    label: "WAITING",
                    color: "medium",
                    icon: "time-outline",
                };
        }
    }

    protected get zaptecWarningsKnown(): boolean {
        return this.asBoolean(
            this.zaptecLive["WarningsKnown"]) === true;
    }

    protected get zaptecDeviceWarnings(): string[] {
        if (!this.zaptecWarningsKnown) {
            return [];
        }

        const codes = this.zaptecLive["WarningCodes"];

        if (typeof codes !== "string" || !codes.trim()) {
            return [];
        }

        return [...new Set(
            codes.split(",")
                .map(code => code.trim())
                .filter(code => code.length > 0)
        )];
    }

    protected zaptecWarningTranslation(code: string): string {
        const prefix = "EVSE_SINGLE.ZAPTEC_CLOUD.";

        return code.startsWith("UNKNOWN_BIT_")
            ? prefix + "UNKNOWN_WARNING"
            : prefix + "WARNING_CODES." + code;
    }

    protected formatZaptecRaw(value: unknown): string {
        return value == null || value === ""
            ? "–"
            : String(value);
    }

    protected get zaptecWarnings(): string[] {
        const warnings: string[] = [];

        if (this.asBoolean(
                this.zaptecLive["PhaseSwitchFailed"]) === true) {
            warnings.push("PHASE_SWITCH_FAILED");
        }

        if (this.asBoolean(
                this.zaptecLive["ResumeFailed"]) === true) {
            warnings.push("RESUME_FAILED");
        }

        return warnings;
    }

    protected formatZaptecNumber(
        value: unknown,
        divisor = 1,
        digits = 0,
        unit = "",
    ): string {
        if (value == null || value === "") {
            return "–";
        }

        const number = Number(value);

        if (!Number.isFinite(number)) {
            return "–";
        }

        return (number / divisor).toLocaleString(undefined, {
            minimumFractionDigits: digits,
            maximumFractionDigits: digits,
        }) + (unit ? " " + unit : "");
    }

    protected formatZaptecAge(value: unknown): string {
        if (value == null || value === "") {
            return "–";
        }

        const seconds = Number(value);

        if (!Number.isFinite(seconds) || seconds < 0) {
            return "–";
        }

        if (seconds < 60) {
            return Math.floor(seconds) + " s";
        }

        if (seconds < 3600) {
            return Math.floor(seconds / 60) + " min";
        }

        return Math.floor(seconds / 3600) + " h "
            + Math.floor(seconds % 3600 / 60) + " min";
    }

    protected get zaptecChargerStateLabel(): string {
        switch (Number(this.zaptecLive["ChargerState"])) {
            case 1: return "STATE_DISCONNECTED";
            case 2: return "STATE_CONNECTED";
            case 3: return "STATE_CHARGING";
            case 5: return "STATE_PAUSED";
            default: return "WAITING";
        }
    }

    protected savingTouBudget = false;

    protected budgetLive: Record<string, any> = {};

    private readonly budgetChannels = [
        "NativeExcessPower",
        "TouExcessPower",
        "BatteryReservedPower",
        "TouBudgetValid",
        "TouBudgetActive",
    ];

    protected readonly socPinFormatter =
        (value: number): string => value + " %";
    protected selectedMode = "";
    protected live: Record<string, any> = {};
    protected readonly modes = [
        { value: "ZERO", label: "EDGE.INDEX.WIDGETS.EVCS.ZERO", icon: "power-outline" },
        { value: "SURPLUS", label: "EDGE.INDEX.WIDGETS.EVCS.SURPLUS", icon: "sunny-outline" },
        { value: "MINIMUM", label: "EDGE.INDEX.WIDGETS.EVCS.MINIMUM", icon: "partly-sunny-outline" },
        { value: "FORCE", label: "EDGE.INDEX.WIDGETS.EVCS.FORCE_CHARGE", icon: "flash-outline" },
        { value: "HYBRID", label: "Hybrid", icon: "swap-horizontal-outline" },
        { value: "TIBBER", label: "Tibber", icon: "plug-outline" },
    ];

    public override updateComponent(config: EdgeConfig): void {
        const id = this.route.snapshot.params["componentId"] ?? this.component?.id;
        if (id) this.component = config.getComponent(id);

        this.evseCluster = config
            .getComponentsByFactory("Evse.Controller.Cluster")
            .find(cluster => {
                const ids = cluster.properties["ctrl.ids"]
                    ?? cluster.properties["ctrl_ids"];

                return cluster.properties.enabled !== false
                    && Array.isArray(ids)
                    && ids.includes(this.component?.id);
            }) ?? null;

        const essId = this.evseCluster?.properties["ess.id"]
            ?? this.evseCluster?.properties["ess_id"]
            ?? "batteryInverter0";

        const resolvedEssId = this.evseCluster
            && typeof essId === "string"
            && essId.length > 0
            ? essId : null;

        if (this.budgetEssId !== resolvedEssId) {
            this.budgetEssCapacity = null;
        }

        this.budgetEssId = resolvedEssId;

        if (this.evseCluster && !this.savingTouBudget) {
            this.useTouBudget =
                this.asBoolean(
                this.evseCluster.properties["useTouBudget"]) === true;

            const soc = Number(
                this.evseCluster.properties["batteryPrioritySoc"] ?? 95);

            this.batteryPrioritySoc = Number.isFinite(soc)
                ? Math.max(0, Math.min(100, soc))
                : 95;
        }
        if (this.component && this.edge) {
            this.handover = HandoverMode.findHandover(this.edge, this.component);

            const tibberId = this.handover?.properties["tibber.id"]
                ?? this.handover?.properties["tibber_id"]
                ?? "tibberSmartCharging0";

            this.tibberComponent = this.handover
                ? config.getComponent(tibberId) ?? null
                : null;

            this.selectedMode = HandoverMode.selectedMode(this.component, this.handover);
            this.chargePointComponent = config.getComponentFromOtherComponentsProperty(this.component.id, "chargePoint.id");
        }
    }

    protected override getChannelAddresses(): ChannelAddress[] {
        const channels: ChannelAddress[] = [];

        if (this.evseCluster) {
            channels.push(...this.budgetChannels.map(
                c => new ChannelAddress(this.evseCluster!.id, c)));
        }

        if (this.budgetEssId) {
            channels.push(new ChannelAddress(
                this.budgetEssId, "Capacity"));
        }

        if (this.tibberComponent) {
            channels.push(...[
                "VehicleSoc",
                "SmartChargingEnabled",
            ].map(c => new ChannelAddress(
                this.tibberComponent!.id, c)));
        }

        if (this.isZaptec && this.chargePointComponent) {
            channels.push(...this.zaptecChannels.map(
                c => new ChannelAddress(
                    this.chargePointComponent!.id, c)));
        }

        if (!this.handover || !this.component) return channels;

        channels.push(...["_PropertyMode", "ActiveOwner",
            "HandoverState", "HandoverReason",
            "EssDischargeBlocked", "AvailablePvSurplus",
            "EffectivePvBudget"]
            .map(c => new ChannelAddress(this.handover!.id, c)));
        channels.push(new ChannelAddress(this.component.id, "_PropertyMode"));
        return channels;
    }

    protected override onCurrentData(data: CurrentData): void {
        const values = data.allComponents;

        this.budgetEssCapacity = null;

        if (this.budgetEssId) {
            const capacity = Number(
                values[this.budgetEssId + "/Capacity"]);

            if (Number.isFinite(capacity) && capacity > 0) {
                this.budgetEssCapacity = capacity;
            }
        }

        this.vehicleSoc = null;
        this.vehicleSmartCharging = null;

        if (this.tibberComponent) {
            const prefix = this.tibberComponent.id + "/";
            const rawSoc = values[prefix + "VehicleSoc"];

            if (rawSoc != null && rawSoc !== "") {
                const soc = Number(rawSoc);
                if (Number.isFinite(soc)
                        && soc >= 0 && soc <= 100) {
                    this.vehicleSoc = soc;
                }
            }

            this.vehicleSmartCharging = this.asBoolean(
                values[prefix + "SmartChargingEnabled"]);
        }

        if (this.evseCluster) {
            for (const key of this.budgetChannels) {
                const value =
                    values[this.evseCluster.id + "/" + key] ?? null;

                this.budgetLive[key] =
                    key === "TouBudgetValid" || key === "TouBudgetActive"
                        ? this.asBoolean(value)
                        : value;
            }
        }

        this.zaptecLive = {};

        if (this.isZaptec && this.chargePointComponent) {
            const prefix = this.chargePointComponent.id + "/";

            for (const key of this.zaptecChannels) {
                this.zaptecLive[key] = values[prefix + key] ?? null;
            }
        }

        if (!this.handover || !this.component) return;
        for (const key of ["ActiveOwner", "HandoverState", "HandoverReason", "EssDischargeBlocked", "AvailablePvSurplus", "EffectivePvBudget"]) {
            this.live[key] = values[this.handover.id + "/" + key];
        }
        if (this.chargePointComponent) this.live["PhaseMode"] = values[this.chargePointComponent.id + "/PhaseMode"];
        const owner = values[this.handover.id + "/_PropertyMode"];
        const native = values[this.component.id + "/_PropertyMode"];
        if (!this.savingMode && owner != null && native != null) {
            this.selectedMode = owner === "HYBRID" || owner === "TIBBER" ? owner : native;
        }
    }

    protected async updateTouBudget(
        enabled: boolean,
        prioritySoc: number,
    ): Promise<void> {

        if (this.savingTouBudget || !this.edge || !this.evseCluster) {
            return;
        }

        if (!Number.isInteger(prioritySoc)
                || prioritySoc < 0 || prioritySoc > 100) {
            return;
        }

        if (enabled === this.useTouBudget
                && prioritySoc === this.batteryPrioritySoc) {
            return;
        }

        this.savingTouBudget = true;

        try {
            await this.edge.updateComponentConfig(
                this.websocket,
                this.evseCluster.id,
                [
                    { name: "useTouBudget", value: enabled },
                    { name: "batteryPrioritySoc", value: prioritySoc },
                ],
            );

            this.useTouBudget = enabled;
            this.batteryPrioritySoc = prioritySoc;

            this.service.toast(
                this.translate.instant("GENERAL.CHANGE_ACCEPTED"),
                "success",
            );
        } catch (reason) {
            const error = reason as {
                error?: { message?: string };
                message?: string;
            };

            this.service.toast(
                this.translate.instant("GENERAL.CHANGE_FAILED") + " — " +
                (error?.error?.message ?? error?.message ?? String(reason)),
                "danger",
            );
        } finally {
            this.savingTouBudget = false;
        }
    }

    protected onTouBudgetChange(value: unknown): void {
        if (value === "native" || value === "tou") {
            void this.updateTouBudget(
                value === "tou", this.batteryPrioritySoc);
        }
    }

    protected onBatteryPrioritySocChange(value: unknown): void {
        if (typeof value === "number") {
            void this.updateTouBudget(this.useTouBudget, value);
        }
    }

    protected async selectMode(mode: string): Promise<void> {
        if (this.savingMode || !this.edge || !this.component || !this.handover) return;
        this.savingMode = true;
        try {
            const current = this.edge.getCurrentConfig()?.getComponent(this.component.id) ?? this.component;
            const handover = HandoverMode.findHandover(this.edge, current);
            if (!handover) throw new Error("Handover controller unavailable");
            await HandoverMode.apply(this.edge, this.websocket, current, handover, mode);
            this.selectedMode = mode;
            this.service.toast(this.translate.instant("GENERAL.CHANGE_ACCEPTED"), "success");
        } catch (reason) {
            const error = reason as { error?: { message?: string }; message?: string };
            this.service.toast(this.translate.instant("GENERAL.CHANGE_FAILED") + " — " +
                (error?.error?.message ?? error?.message ?? String(reason)) + " — Check both controller modes.", "danger");
        } finally {
            this.savingMode = false;
        }
    }

    protected override onIsInitialized(): void {
        AssertionUtils.assertIsDefined(this.component);
        this.chargePointComponent = this.config.getComponentFromOtherComponentsProperty(
            this.component.id,
            "chargePoint.id",
        );

        const evseChargepoint: EvseChargepoint | null = EvseChargepoint.getEvseChargepoint(this.chargePointComponent);
        if (evseChargepoint == null || this.chargePointComponent == null) {
            return;
        }

        this.img = evseChargepoint.img;

        this.payloadFactory = new EvsePayloadFactory(this.edge, this.userService);
    }

    protected override getFormGroup(): FormGroup {
        AssertionUtils.assertIsDefined(this.component);
        return this.formBuilder.group({
            mode: new FormControl(this.component.properties.mode),
        });
    }

    protected hideFooter() {
        this.showNewFooter = !this.showNewFooter;
    }
}

export interface OneTaskVM {
    start: string;
    end: string;
    mode: string;
}
