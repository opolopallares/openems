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

    protected evseCluster: EdgeConfig.Component | null = null;
    protected useTouBudget = false;
    protected batteryPrioritySoc = 95;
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
                    && ids.includes(this.component?.id)
                    && typeof cluster.properties["useTouBudget"] === "boolean";
            }) ?? null;

        if (this.evseCluster && !this.savingTouBudget) {
            this.useTouBudget =
                this.evseCluster.properties["useTouBudget"] === true;

            const soc = Number(
                this.evseCluster.properties["batteryPrioritySoc"] ?? 95);

            this.batteryPrioritySoc = Number.isFinite(soc)
                ? Math.max(0, Math.min(100, soc))
                : 95;
        }
        if (this.component && this.edge) {
            this.handover = HandoverMode.findHandover(this.edge, this.component);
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

        if (!this.handover || !this.component) return channels;

        channels.push(...["_PropertyMode", "ActiveOwner",
            "HandoverState", "HandoverReason",
            "EssDischargeBlocked", "AvailablePvSurplus",
            "EffectivePvBudget"]
            .map(c => new ChannelAddress(this.handover!.id, c)));
        channels.push(new ChannelAddress(this.component.id, "_PropertyMode"));
        if (this.chargePointComponent?.factoryId === "Evse.ChargePoint.Zaptec") {
            channels.push(new ChannelAddress(this.chargePointComponent.id, "PhaseMode"));
        }
        return channels;
    }

    protected override onCurrentData(data: CurrentData): void {
        const values = data.allComponents;

        if (this.evseCluster) {
            for (const key of this.budgetChannels) {
                this.budgetLive[key] =
                    values[this.evseCluster.id + "/" + key] ?? null;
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
