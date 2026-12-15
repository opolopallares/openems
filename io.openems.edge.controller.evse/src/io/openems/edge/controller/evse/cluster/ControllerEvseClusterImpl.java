package io.openems.edge.controller.evse.cluster;

import static io.openems.edge.controller.evse.scheduler.EvseEnergyScheduler.buildEnergyScheduleHandler;
import static io.openems.edge.energy.api.handler.RescheduleMode.OPTIMIZE_CURRENT_PERIOD;
import static org.osgi.service.component.annotations.ReferenceCardinality.MULTIPLE;
import static org.osgi.service.component.annotations.ReferencePolicy.DYNAMIC;
import static org.osgi.service.component.annotations.ReferencePolicyOption.GREEDY;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import org.osgi.service.component.ComponentContext;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.metatype.annotations.Designate;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;

import io.openems.common.exceptions.OpenemsError.OpenemsNamedException;
import io.openems.common.referencetarget.GenerateTargetsFromReferences;
import io.openems.edge.common.component.AbstractOpenemsComponent;
import io.openems.edge.common.component.ComponentManager;
import io.openems.edge.common.component.OpenemsComponent;
import io.openems.edge.common.jsonapi.ComponentJsonApi;
import io.openems.edge.common.jsonapi.JsonApiBuilder;
import io.openems.edge.common.sum.Sum;
import io.openems.edge.common.userevent.schedule.Schedule;
import io.openems.edge.common.userevent.schedule.ScheduleEditor;
import io.openems.edge.controller.api.Controller;
import io.openems.edge.controller.ess.timeofusetariff.StateMachine;
import io.openems.edge.controller.ess.timeofusetariff.TimeOfUseTariffController;
import io.openems.edge.controller.evse.cluster.jsonrpc.GetSchedule;
import io.openems.edge.controller.evse.cluster.powerdistribute.EvsePowerDistributionManager;
import io.openems.edge.controller.evse.cluster.powerdistribute.RunParams;
import io.openems.edge.controller.evse.cluster.powerdistribute.TouExcessPowerSupplier;
import io.openems.edge.controller.evse.cluster.powerdistribute.TouExcessPowerSupplier.BatteryStrategy;
import io.openems.edge.controller.evse.cluster.powerdistribute.ramp.LimitIncreaseByPercentageRamp;
import io.openems.edge.controller.evse.cluster.powerdistribute.ramp.PowerDistributionRamp;
import io.openems.edge.controller.evse.scheduler.EvseEnergyScheduler;
import io.openems.edge.controller.evse.scheduler.EvseEnergyScheduler.ClusterScheduleContext;
import io.openems.edge.controller.evse.scheduler.EvseEnergyScheduler.OptimizationContext;
import io.openems.edge.controller.evse.single.ControllerEvseSingle;
import io.openems.edge.controller.evse.single.Mode;
import io.openems.edge.controller.evse.single.Params;
import io.openems.edge.controller.evse.userevent.EvseUserEventManager;
import io.openems.edge.energy.api.EnergySchedulable;
import io.openems.edge.energy.api.handler.DifferentModes.Modes.JointModes.JointMode;
import io.openems.edge.energy.api.handler.DifferentModes.Period;
import io.openems.edge.energy.api.handler.EnergyScheduleHandler;
import io.openems.edge.energy.api.handler.EshWithDifferentModes;
import io.openems.edge.ess.api.ManagedSymmetricEss;

@Designate(ocd = Config.class, factory = true)
@Component(//
		name = ControllerEvseClusterImpl.COMPONENT_NAME, //
		immediate = true, //
		configurationPolicy = ConfigurationPolicy.REQUIRE //
)
@GenerateTargetsFromReferences("ctrls")
public class ControllerEvseClusterImpl extends AbstractOpenemsComponent
		implements OpenemsComponent, ControllerEvseCluster, Controller, ComponentJsonApi, EnergySchedulable {

	public static final String COMPONENT_NAME = "Evse.Controller.Cluster";

    private static final int LIMIT_CHARGE_HEADROOM = 100;

	@Reference
	private ComponentManager componentManager;

	@Reference
	private Sum sum;

	private Config config;
	private EshWithDifferentModes<JointMode<Mode>, OptimizationContext, ClusterScheduleContext> energyScheduleHandler;
	private PowerDistributionRamp powerDistributionRamp;

	private final Consumer<Schedule<EvseUserEventManager.RunContext, EvseUserEventManager.EshContext>> onSingleScheduleUpdate = _ -> {
		Optional.ofNullable(this.energyScheduleHandler).ifPresent(esh -> esh
				.triggerReschedule("ControllerEvseClusterImpl::onSingleScheduleUpdate()", OPTIMIZE_CURRENT_PERIOD));
	};

	// TODO sort by configuration
	private List<ControllerEvseSingle> ctrls = new CopyOnWriteArrayList<ControllerEvseSingle>();

	@Reference(name = "ctrls", cardinality = MULTIPLE, policy = DYNAMIC, policyOption = GREEDY, //
			target = "(&(id=${config.ctrl_ids})(enabled=true))")
	private void bindController(ControllerEvseSingle ctrl) {
		this.ctrls.add(ctrl);
		ctrl.getUserEventManager().getOnUpdatedSchedule().subscribe(this.onSingleScheduleUpdate);
		Optional.ofNullable(this.energyScheduleHandler).ifPresent(
				esh -> esh.triggerReschedule("ControllerEvseClusterImpl::bindController()", OPTIMIZE_CURRENT_PERIOD));
	}

	@SuppressWarnings("unused")
	private void unbindController(ControllerEvseSingle ctrl) {
		this.ctrls.remove(ctrl);
		ctrl.getUserEventManager().getOnUpdatedSchedule().unsubscribe(this.onSingleScheduleUpdate);
		Optional.ofNullable(this.energyScheduleHandler).ifPresent(
				esh -> esh.triggerReschedule("ControllerEvseClusterImpl::unbindController()", OPTIMIZE_CURRENT_PERIOD));
	}

	@SuppressWarnings("unused")
	private void updatedController(ControllerEvseSingle ctrl) {
		this.energyScheduleHandler.triggerReschedule("ControllerEvseClusterImpl::modifiedController()",
				OPTIMIZE_CURRENT_PERIOD);
	}

	public ControllerEvseClusterImpl() {
		super(//
				OpenemsComponent.ChannelId.values(), //
				ControllerEvseCluster.ChannelId.values(), //
				Controller.ChannelId.values() //
		);
	}

	@Activate
	private void activate(ComponentContext context, Config config) throws OpenemsNamedException {
		super.activate(context, config.id(), config.alias(), config.enabled());
		this.config = config;
		this.powerDistributionRamp = new LimitIncreaseByPercentageRamp(
				EvsePowerDistributionManager.MAX_PERCENTAGE_CHANGE_PER_SECOND, this.componentManager.getClock());

		this.energyScheduleHandler = buildEnergyScheduleHandler(this, //
				() -> ControllerEvseClusterImpl.this.componentManager.getClock(), //
				() -> new EvseEnergyScheduler.ClusterEshConfig(//
						this.config.distributionStrategy(), //
						this.config.logVerbosity(), //
						this.config.enabled() //
								? this.ctrls.stream() //
										.collect(ImmutableMap.toImmutableMap(//
												OpenemsComponent::id, //
												ControllerEvseSingle::getParams)) //
								: ImmutableMap.of(), //
						this.config.useTouBudget(), //
						this.config.touController_id(), //
						this.config.batteryPrioritySoc()));
	}

	@Override
	@Deactivate
	protected void deactivate() {
		super.deactivate();
	}

	@Override
	public void run() {
		final var eshPeriod = this.energyScheduleHandler.getCurrentPeriod();
		final var eshMode = Optional.ofNullable(eshPeriod) //
				.map(Period::mode) //
				.orElse(null);

		var params = ImmutableList.<RunParams>builder();
		for (var ctrl : this.ctrls) {
			var p = ctrl.getParams();
			if (p != null) {
				int chargedWhSinceLastCycle = ctrl.getCommandsForCluster().increaseChargeSessionEnergy();
				params.add(this.runEvent(p, eshMode, chargedWhSinceLastCycle));
			}
		}

		var distributionManager = new EvsePowerDistributionManager(params.build(), this.config.distributionStrategy(),
				this.powerDistributionRamp, this.config.logVerbosity(),
				this.createExcessPowerSupplier(), this.componentManager.getClock());
		distributionManager.runAndApply(this.ctrls);
	}

    EvsePowerDistributionManager.ExcessPowerSupplier createExcessPowerSupplier() {
        final boolean useTouBudget = this.config.useTouBudget();

        final var nativeSupplier =
                new EvsePowerDistributionManager.SumExcessPowerSupplier(this.sum);

        final var touSupplier =
                this.createTouExcessPowerSupplier();

        return totalEvseChargePower -> {
            final int nativeBudget =
                    nativeSupplier.getTotalExcessPower(totalEvseChargePower);

            final var touBudget =
                    touSupplier.calculateBudget(totalEvseChargePower);

            this.channel(ControllerEvseCluster.ChannelId.NATIVE_EXCESS_POWER)
                    .setNextValue(nativeBudget);

            this.channel(ControllerEvseCluster.ChannelId.TOU_EXCESS_POWER)
                    .setNextValue(touBudget.valid()
                            ? touBudget.touExcessPower() : null);

            this.channel(ControllerEvseCluster.ChannelId.BATTERY_RESERVED_POWER)
                    .setNextValue(touBudget.valid()
                            ? touBudget.batteryReservedPower() : null);

            this.channel(ControllerEvseCluster.ChannelId.TOU_BUDGET_VALID)
                    .setNextValue(touBudget.valid());

            this.channel(ControllerEvseCluster.ChannelId.TOU_BUDGET_ACTIVE)
                    .setNextValue(useTouBudget);

            return useTouBudget
                    ? touBudget.touExcessPower()
                    : nativeBudget;
        };
    }

    private TouExcessPowerSupplier createTouExcessPowerSupplier() {
        final Integer gridActivePower =
                this.sum.getGridActivePower().get();
        final Integer essDischargePower =
                this.sum.getEssDischargePower().get();

        BatteryStrategy strategy = null;
        Integer allowedChargePower = null;
        Integer limitChargePower = null;
        Integer batterySoc = null;

        try {
            final TimeOfUseTariffController tou =
                    this.componentManager.getComponent(
                            this.config.touController_id());

            final ManagedSymmetricEss ess =
                    this.componentManager.getComponent(
                            this.config.ess_id());

            if (tou.isEnabled() && ess.isEnabled()
                    && tou.getScheduledStateChannel().value().isDefined()) {

                final StateMachine state = tou.getScheduledState();

                strategy = switch (state) {
                case BALANCING, DELAY_DISCHARGE ->
                    BatteryStrategy.BALANCING;

                case DELAY_CHARGE ->
                    BatteryStrategy.DELAY_CHARGE;

                case LIMIT_CHARGE ->
                    BatteryStrategy.LIMIT_CHARGE;

                default ->
                    BatteryStrategy.NATIVE;
                };

                allowedChargePower =
                        ess.getAllowedChargePower().get();

                limitChargePower =
                        tou.getLimitChargePower().get();

                batterySoc =
                        ess.getSoc().get();

                // A missing LIMIT_CHARGE limit means BALANCING
                // in the native TOU controller. Only accept this
                // fallback with valid ESS data and actual BALANCING.
                if (state == StateMachine.LIMIT_CHARGE
                        && limitChargePower == null
                        && batterySoc != null
                        && batterySoc >= 0
                        && batterySoc <= 100
                        && allowedChargePower != null
                        && allowedChargePower <= 0
                        && ess.getCapacity().orElse(0) > 0
                        && tou.getStateMachineChannel().value().isDefined()
                        && tou.getStateMachine() == StateMachine.BALANCING) {
                    strategy = BatteryStrategy.BALANCING;
                }
            }

        } catch (OpenemsNamedException | ClassCastException e) {
            // Missing or incompatible components:
            // fail closed for TOU-based surplus allocation.
            strategy = null;
        }

        return new TouExcessPowerSupplier(
                gridActivePower,
                essDischargePower,
                strategy,
                allowedChargePower,
                limitChargePower,
                batterySoc,
                this.config.batteryPrioritySoc(),
                LIMIT_CHARGE_HEADROOM);
    }

	private RunParams runEvent(Params params, JointMode<Mode> eshModes, int chargedWhSinceLastCycle) {
		var activeEvent = params.userEvents().getActiveEvent();
		if (activeEvent == null) {
			return new RunParams(params, params.mode(), RunParams.Options.empty());
		}

		final var eshMode = eshModes != null ? eshModes.getMode(params.ctrlSingleId()) : null;
		var context = new EvseUserEventManager.RunContext(//
				eshMode, //
				params.mode(), //
				chargedWhSinceLastCycle, //
				params.createApplySetPointForAllPhases(), //
				params.combinedAbilities().chargePointAbilities().isEvConnected() //
		);
		if (activeEvent.isExecutionPossible(context)) {
			activeEvent.run(context, new ScheduleEditor() {
				@Override
				public void markEventAsCompleted() {
					params.userEvents().completeEvent(activeEvent);
					params.chargeSession().markUserEventAsCompleted(activeEvent.getKey());
				}
			});
		}

		final var targetMode = context.getModeToApply() != null //
				? context.getModeToApply()
				: params.mode();
		return new RunParams(params, targetMode, RunParams.Options.empty());
	}

	@Override
	public EnergyScheduleHandler getEnergyScheduleHandler() {
		return this.energyScheduleHandler;
	}

	@Override
	public void buildJsonApiRoutes(JsonApiBuilder builder) {
		builder.handleRequest(new GetSchedule(), call -> {
			return GetSchedule.Response.create(call.getRequest(), this.energyScheduleHandler);
		});
	}
}
