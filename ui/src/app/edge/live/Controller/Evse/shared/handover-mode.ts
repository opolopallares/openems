import { Edge, EdgeConfig, Websocket } from "src/app/shared/shared";

export class HandoverMode {
    public static findHandover(edge: Edge, component: EdgeConfig.Component): EdgeConfig.Component | null {
        return (edge.getCurrentConfig()?.getComponentsByFactory("Controller.Evse.Handover") ?? [])
            .find(c => c.properties["evse.id"] === component.id && c.properties.enabled === true) ?? null;
    }

    public static selectedMode(component: EdgeConfig.Component, handover: EdgeConfig.Component | null): string {
        const owner = handover?.properties.mode;
        return owner === "HYBRID" || owner === "TIBBER" ? owner : component.properties.mode;
    }

    public static async apply(edge: Edge, websocket: Websocket, current: EdgeConfig.Component, handover: EdgeConfig.Component, selected: string): Promise<void> {
        if (!["ZERO", "SURPLUS", "MINIMUM", "FORCE", "HYBRID", "TIBBER"].includes(selected)) throw new Error("Invalid charging mode");
        const owner = selected === "HYBRID" || selected === "TIBBER" ? selected : "OPENEMS";
        const native = selected === "HYBRID" ? "SURPLUS" : selected === "TIBBER" ? "ZERO" : selected;
        const update = (id: string, value: string) =>
            edge.updateComponentConfig(websocket, id, [{ name: "mode", value }]);
            if (handover.properties.mode !== owner) {
                // HYBRID requires SURPLUS. Set it before entering HYBRID;
                // leave HYBRID before selecting another native mode.
                if (owner === "HYBRID") {
                    if (current.properties.mode !== "SURPLUS") await update(current.id, "SURPLUS");
                    await update(handover.id, owner);
                } else {
                    if (handover.properties.mode !== "HYBRID" && current.properties.mode !== "ZERO") {
                        await update(current.id, "ZERO");
                    }
                    await update(handover.id, owner);
                    await update(current.id, native);
                }
            } else if (current.properties.mode !== native) {
                await update(current.id, native);
            }
    }
}
