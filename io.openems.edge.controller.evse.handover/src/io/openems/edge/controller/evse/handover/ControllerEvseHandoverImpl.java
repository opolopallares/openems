package io.openems.edge.controller.evse.handover;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.concurrent.CompletableFuture;
import java.util.function.LongSupplier;
import io.openems.edge.energy.api.EnergySchedulable;
import io.openems.edge.energy.api.handler.EshWithDifferentModes;
import io.openems.edge.energy.api.handler.DifferentModes.Modes.JointModes.JointMode;
import org.osgi.service.component.ComponentContext;
import org.osgi.service.component.annotations.*;
import org.osgi.service.metatype.annotations.Designate;
import io.openems.common.exceptions.OpenemsError.OpenemsNamedException;
import io.openems.edge.common.component.*;
import io.openems.edge.controller.evse.single.EvseSingleState;
import io.openems.edge.common.sum.Sum;
import io.openems.edge.common.type.Phase.SingleOrAllPhase;
import io.openems.edge.controller.api.Controller;
import io.openems.edge.controller.evse.cluster.ControllerEvseCluster;
import io.openems.edge.controller.evse.single.ControllerEvseSingle;
import io.openems.edge.controller.evse.single.Mode;
import io.openems.edge.ess.api.ManagedSymmetricEss;
import io.openems.edge.ess.api.HybridEss;
import io.openems.edge.ess.power.api.Pwr;
import io.openems.edge.ess.power.api.Relationship;
import io.openems.edge.evse.chargepoint.zaptec.EvseChargePointZaptec;
import io.openems.edge.tibber.smartcharging.TibberCommandException;
import io.openems.edge.tibber.smartcharging.TibberSmartCharging;

@Designate(ocd=Config.class, factory=true)
@Component(name="Controller.Evse.Handover", immediate=true, configurationPolicy=ConfigurationPolicy.REQUIRE)
public class ControllerEvseHandoverImpl extends AbstractOpenemsComponent implements ControllerEvseHandover, Controller, OpenemsComponent {
 private enum State { START, TIBBER, TAKEOVER, OPENEMS, RETURN, FAULT }
 @Reference private ComponentManager componentManager;
 @Reference private Sum sum;
 private Config config;
 private boolean configurationMismatch;

 private EvseChargePointZaptec zaptec;
 private State state=State.START;

 private final long monotonicOrigin = System.nanoTime();

 private LongSupplier monotonicMillis =
     () -> (System.nanoTime() - this.monotonicOrigin) / 1_000_000L;

 void setMonotonicMillis(LongSupplier source) {
  this.monotonicMillis = java.util.Objects.requireNonNull(source);
 }
 private RestFailoverMonitor restFailoverMonitor =
     new RestFailoverMonitor();
 private long stateSince, highSince=-1, lowSince=-1, idleSince=-1, retryAt;
 private CompletableFuture<?> pending;
 private CompletableFuture<TibberSmartCharging.DisableResult> pendingDisable;
 private boolean blocked=false;
 private long pendingSince;
 private boolean pendingTimedOut;
  private boolean takeoverRecoveryRequired;

    private TibberSmartCharging lastTibberInstance;
    private long lastTibberLifecycleEpoch;
    private TibberSmartCharging commandSnapshotSource;
    private long commandSnapshotGeneration;
    private long commandSnapshotLifecycleEpoch;
    private boolean awaitingFreshSnapshot;

    private void armSnapshotBarrier(TibberSmartCharging tibber) {
        var snapshot = tibber.getStatusSnapshot();
        this.commandSnapshotSource = tibber;
        this.commandSnapshotGeneration = snapshot.generation();
        this.commandSnapshotLifecycleEpoch = snapshot.lifecycleEpoch();
        this.awaitingFreshSnapshot = true;
    }

    private boolean acceptSnapshot(
            TibberSmartCharging tibber,
            TibberSmartCharging.StatusSnapshot snapshot) {

        if (!snapshot.isValid()) {
            return false;
        }

        if (!this.awaitingFreshSnapshot) {
            return true;
        }

        if (this.pending != null) {
            return false;
        }

        if (this.commandSnapshotSource != tibber
                || this.commandSnapshotLifecycleEpoch
                        != snapshot.lifecycleEpoch()) {
            // The previous command has completed, but the component
            // instance or activation lifecycle has changed.
            // Establish a new baseline and wait for another observation.
            this.commandSnapshotSource = tibber;
            this.commandSnapshotGeneration = snapshot.generation();
            this.commandSnapshotLifecycleEpoch = snapshot.lifecycleEpoch();

            LOG.info("Tibber lifecycle changed; waiting for fresh status");

            return false;
        }

        if (snapshot.generation() <= this.commandSnapshotGeneration) {
            return false;
        }

        this.awaitingFreshSnapshot = false;
        this.commandSnapshotSource = null;
        return true;
    }
 private String reason="Startup";

 private static final org.slf4j.Logger LOG =
     org.slf4j.LoggerFactory.getLogger(ControllerEvseHandoverImpl.class);

 private TibberOwnershipStore ownershipStore;
 private TibberOwnershipStore.State ownershipState;
 private String ownershipIdentity;
 private boolean disableConfirmed;
 private long disableConfirmationDeadline;
 public ControllerEvseHandoverImpl() { super(OpenemsComponent.ChannelId.values(), Controller.ChannelId.values(), ControllerEvseHandover.ChannelId.values()); }
 @Activate private void activate(ComponentContext context, Config config) {
  this.config=config;
  super.activate(context,config.id(),config.alias(),config.enabled());
 }

 @Modified
 private synchronized void modified(ComponentContext context, Config config) {
     boolean sameDependencies =
             this.config.id().equals(config.id())
             && this.config.zaptec_id().equals(config.zaptec_id())
             && this.config.tibber_id().equals(config.tibber_id())
             && this.config.evse_id().equals(config.evse_id())
             && this.config.cluster_id().equals(config.cluster_id())
             && this.config.ess_id().equals(config.ess_id())
             && this.config.stateDirectory().equals(config.stateDirectory());

     if (!sameDependencies || this.configurationMismatch
             || this.config.enabled() != config.enabled()) {
         if (this.zaptec != null) {
             this.zaptec.cancelLocalControlPreparation();
         }
         this.restFailoverMonitor = new RestFailoverMonitor();
         this.highSince = -1;
         this.lowSince = -1;
         this.idleSince = -1;
         this.blocked = true;
         transition(State.START, this.monotonicMillis.getAsLong(),
                 "Configuration lifecycle changed; revalidating ownership");
         if (this.lastTibberInstance != null) {
             this.armSnapshotBarrier(this.lastTibberInstance);
         }
     }

     this.configurationMismatch = !sameDependencies;

     if (!sameDependencies || !config.enabled()) {
         if (this.zaptec != null) {
             this.zaptec.cancelLocalControlPreparation();
             this.zaptec.setControlSuspended(true);
             this.zaptec.setExternalControlActive(true);
         }
     }

     if (!sameDependencies) {
         LOG.error("Handover dependency change requires controlled reinitialization");
         return;
     }

     super.modified(context, config.id(), config.alias(), config.enabled());
     this.config = config;
 }

 @Override @Deactivate protected synchronized void deactivate() {
  if (this.zaptec!=null) {
   this.zaptec.cancelLocalControlPreparation();
   this.zaptec.setControlSuspended(true);
   this.zaptec.setExternalControlActive(true);
  }
  super.deactivate();
 }
 private void transition(State next,long now,String why) { if(state!=next){state=next;stateSince=now;} reason=why; }
 private void publish(ControllerEvseHandover.ChannelId id,Object value){this.channel(id).setNextValue(value);}
 private static long elapsed(long now,long since){return since<0?0:now-since;}
 private void initializeOwnership(TibberSmartCharging tibber) {
  var identity=tibber.getOwnershipIdentity();

  if(ownershipStore!=null) {
   if(!identity.equals(ownershipIdentity)) {
    throw new IllegalStateException("Tibber ownership identity changed");
   }
   return;
  }

  try {
   var store=new TibberOwnershipStore(
       config.stateDirectory(), config.id(), identity);
   var stored=store.load();

   ownershipIdentity=identity;
   ownershipState=stored;
   ownershipStore=store;

   LOG.info("Loaded Tibber ownership state: {}", stored);
  } catch(IOException e) {
   throw new UncheckedIOException("Cannot load Tibber ownership state",e);
  }
 }

 private void saveOwnership(TibberOwnershipStore.State next) {
  if(ownershipState==next) return;

  try {
   ownershipStore.save(next);
   LOG.info("Tibber ownership state: {} -> {}",ownershipState,next);
   ownershipState=next;
  } catch(IOException e) {
   throw new UncheckedIOException("Cannot save Tibber ownership state",e);
  }
 }

 Integer resolveEffectivePvBudget(Integer nativeSurplus) {
  try {
   OpenemsComponent component =
       this.componentManager.getComponent(this.config.cluster_id());

   if (!(component instanceof ControllerEvseCluster cluster)) {
    return nativeSurplus;
   }

   if (!cluster.isEnabled()) {
    return null;
   }

   var active = cluster.channel(
       ControllerEvseCluster.ChannelId.TOU_BUDGET_ACTIVE)
       .value().get();

   if (Boolean.FALSE.equals(active)) {
    return nativeSurplus;
   }

   if (!Boolean.TRUE.equals(active)) {
    return null;
   }

   var valid = cluster.channel(
       ControllerEvseCluster.ChannelId.TOU_BUDGET_VALID)
       .value().get();

   if (!Boolean.TRUE.equals(valid)) {
    return null;
   }

   var budget = cluster.channel(
       ControllerEvseCluster.ChannelId.TOU_EXCESS_POWER)
       .value().get();

   if (!(budget instanceof Integer watts) || watts < 0) {
    return null;
   }

   return watts;

  } catch (OpenemsNamedException e) {
   // Preserve compatibility with configurations without an EVSE cluster.
   return nativeSurplus;
  }
 }

 private boolean observeSchedule() {
  String start=null;
  Integer power=null;
  Boolean requested=null;
  String status="UNAVAILABLE";
  try {
   EnergySchedulable cluster=componentManager.getComponent(config.cluster_id());
   if(cluster.isEnabled() && cluster.getEnergyScheduleHandler() instanceof EshWithDifferentModes<?, ?, ?> esh) {
    var schedule=esh.getSchedule();
    if(!schedule.isEmpty()) {
     var now=componentManager.getClock().instant();
     requested=false;
     status="NO_GRID_CHARGE";
     for(var entry:schedule.entrySet()) {
      var period=entry.getValue();
      var begin=entry.getKey().toInstant();
      if(!begin.plus(period.duration().duration).isAfter(now)) continue;
      if(!(period.mode() instanceof JointMode<?> joint)) continue;
      var mode=joint.getMode(config.evse_id());
      if(mode!=Mode.FORCE && mode!=Mode.MINIMUM) continue;
      int wh=period.energyFlow().getManagedConsumption(config.evse_id());
      if(wh<=0) continue;
      start=entry.getKey().toString();
      power=period.duration().convertEnergyToPower(wh);
      requested=!begin.isAfter(now.plusSeconds(Math.max(0,config.scheduleLeadSeconds())));
      status=requested?"DUE":"PLANNED";
      break;
     }
    }
   }
  } catch(OpenemsNamedException|RuntimeException e) {
   start=null; power=null; requested=null;
   status="ERROR: "+e.getClass().getSimpleName();
  }
  publish(ControllerEvseHandover.ChannelId.NEXT_SCHEDULED_CHARGE,start);
  publish(ControllerEvseHandover.ChannelId.SCHEDULED_CHARGE_POWER,power);
  publish(ControllerEvseHandover.ChannelId.SCHEDULE_TAKEOVER_REQUESTED,requested);
  publish(ControllerEvseHandover.ChannelId.SCHEDULE_OBSERVER_STATUS,status);
  return Boolean.TRUE.equals(requested);
 }
 @Override public synchronized void run() throws OpenemsNamedException {
  if(!isEnabled()) return;
  boolean scheduleDue=observeSchedule();
  long now=this.monotonicMillis.getAsLong();
  if(stateSince==0) stateSince=now;
  boolean essConstraintApplied=false;
  try {
  zaptec=componentManager.getComponent(config.zaptec_id());

   var restState=this.restFailoverMonitor.update(
       zaptec.isRestCommunicationHealthy(),
       now,
       config.restFailureTimeoutSeconds(),
       config.restRecoverySeconds());

   publish(ControllerEvseHandover.ChannelId.REST_FAILOVER_STATE,
       restState.name());
   publish(ControllerEvseHandover.ChannelId.REST_FAILOVER_REQUIRED,
       this.restFailoverMonitor.isFailoverRequired());
   publish(ControllerEvseHandover.ChannelId.REST_LOCAL_CONTROL_ALLOWED,
       this.restFailoverMonitor.isLocalControlAllowed());

  // Default to passive before resolving other dependencies, except established local ownership.
  if (this.configurationMismatch
       || !this.restFailoverMonitor.isLocalControlAllowed()
       || state!=State.OPENEMS) {
    zaptec.setControlSuspended(true);
   }
   if(state!=State.OPENEMS) zaptec.setExternalControlActive(true);
   TibberSmartCharging tibber=componentManager.getComponent(config.tibber_id());
    initializeOwnership(tibber);
   ControllerEvseSingle evse=componentManager.getComponent(config.evse_id());
   ManagedSymmetricEss ess=componentManager.getComponent(config.ess_id());
   if(pending!=null && pending.isDone()) {
    if(pending.isCompletedExceptionally() || pending.isCancelled()) {
        retryAt=now+15000;
        disableConfirmed=false;

        if(pendingDisable!=null && !pending.isCancelled()) {
            try {
                pendingDisable.join();
            } catch(java.util.concurrent.CompletionException e) {
                var cause=TibberCommandException.unwrap(e);

                if(cause instanceof TibberCommandException commandError) {
                    switch(commandError.getOutcome()) {
                    case NOT_EXECUTED -> {
                        saveOwnership(TibberOwnershipStore.State.NONE);
                    }
                    case OUTCOME_UNKNOWN -> {
                        // Preserve DISABLING until ownership is reconciled.
                    }
                    case ACKNOWLEDGED -> {
                        // Mutation acknowledged; fresh status still required.
                        saveOwnership(TibberOwnershipStore.State.DISABLED_BY_OPENEMS);
                    }
                    }
                }
                // Untyped failures remain ambiguous.
            }
        }
    }
    else {
      retryAt=now+2000;
      if(pendingDisable!=null) {
       switch(pendingDisable.join()) {
        case DISABLED_BY_REQUEST -> {
         saveOwnership(TibberOwnershipStore.State.DISABLED_BY_OPENEMS);
         disableConfirmed=true;
         disableConfirmationDeadline=now+config.timeoutSeconds()*1000L;
        }
        case ALREADY_DISABLED -> {
         saveOwnership(TibberOwnershipStore.State.NONE);
         disableConfirmed=false;
        }
        case SUSPENDED -> {
         saveOwnership(TibberOwnershipStore.State.NONE);
         disableConfirmed=false;
         transition(State.TAKEOVER,now,
             "Tibber suspended; waiting for fresh feedback");
        }
       }
      }
     }
    pending=null;
     pendingDisable=null;
    pendingTimedOut=false;
   }
   var snapshot=tibber.getStatusSnapshot();

        if (this.lastTibberInstance != null
                && (this.lastTibberInstance != tibber
                    || this.lastTibberLifecycleEpoch
                            != snapshot.lifecycleEpoch())) {

            zaptec.cancelLocalControlPreparation();
            zaptec.setControlSuspended(true);
            zaptec.setExternalControlActive(true);

            if (!this.awaitingFreshSnapshot) {
                this.commandSnapshotSource = tibber;
                this.commandSnapshotGeneration = snapshot.generation();
                this.commandSnapshotLifecycleEpoch =
                        snapshot.lifecycleEpoch();
                this.awaitingFreshSnapshot = true;
            }

            if (state == State.OPENEMS) {
                transition(State.TAKEOVER, now,
                        "Tibber lifecycle changed; revalidating ownership");
            }

            LOG.info("Tibber component instance or lifecycle changed");
        }

        this.lastTibberInstance = tibber;
        this.lastTibberLifecycleEpoch = snapshot.lifecycleEpoch();
        String status=snapshot.status();
        String charging=snapshot.chargingStatus();
   boolean restLocalAllowed=this.restFailoverMonitor.isLocalControlAllowed();
    boolean restFailoverRequired=this.restFailoverMonitor.isFailoverRequired();
   Integer power=zaptec.getActivePower().get();
   Integer grid=sum.getGridActivePower().get();
   Integer battery=ess instanceof HybridEss h?h.getDcDischargePower().get():ess.getActivePower().get();
   Integer surplus=power==null||grid==null||battery==null?null:power-grid-battery;
   publish(ControllerEvseHandover.ChannelId.AVAILABLE_PV_SURPLUS,surplus);

   Integer effectivePvBudget=this.resolveEffectivePvBudget(surplus);
   publish(ControllerEvseHandover.ChannelId.EFFECTIVE_PV_BUDGET,
       effectivePvBudget);
   var params=evse.getParams();
   Mode base=params.mode();
   String actual=evse.channel(ControllerEvseSingle.ChannelId.ACTUAL_MODE).value().asOptionString();
   boolean healthy=tibber.isEnabled() && snapshot.isValid();
        boolean freshFeedback=acceptSnapshot(tibber,snapshot);
   boolean valid=healthy && evse.isEnabled() && zaptec.isEnabled() && ess.isEnabled() && config.takeoverPower()>config.releasePower() && config.releasePower()>=0 && config.timeoutSeconds()>0
        && config.restFailureTimeoutSeconds()>0
        && config.restRecoverySeconds()>0;
   boolean measuredCharging=power!=null && power>config.chargingThreshold();
   boolean connected=params.combinedAbilities().chargePointAbilities().isEvConnected();
   boolean externalCharging=measuredCharging || (healthy && connected && "charging".equalsIgnoreCase(charging));
   boolean high=effectivePvBudget!=null
       && effectivePvBudget>=config.takeoverPower()
       && !externalCharging && connected;
   boolean low=effectivePvBudget==null
       || effectivePvBudget<config.releasePower();
   highSince=high?(highSince<0?now:highSince):-1;
   lowSince=low?(lowSince<0?now:lowSince):-1;
   boolean hybrid=config.mode()==OwnershipMode.HYBRID;
   boolean scheduleTakeover=hybrid && connected && scheduleDue;
   boolean holdingLocal=state==State.OPENEMS || state==State.TAKEOVER;
   boolean minimumOwnership=state==State.OPENEMS
       && elapsed(now,stateSince)<config.minimumOwnershipSeconds()*1000L;
   boolean pvTakeover=holdingLocal
       ? lowSince<0 || elapsed(now,lowSince)<config.releaseSeconds()*1000L
       : high && elapsed(now,highSince)>=config.takeoverSeconds()*1000L;
   boolean tibberPassive = "off".equals(status)
       || "suspended".equals(status);
    boolean wantLocal=!this.configurationMismatch && restLocalAllowed && (config.mode()==OwnershipMode.OPENEMS
       || (hybrid && !zaptec.isPhaseAbortLatched()
          && base==Mode.SURPLUS && connected
           && (scheduleTakeover || minimumOwnership || pvTakeover)));

   // Suspension means Smart Charging is enabled again,
   // but does not revoke local control.
   if(state==State.OPENEMS && healthy && freshFeedback
       && pending==null && "suspended".equals(status)
       && ownershipState==TibberOwnershipStore.State.DISABLED_BY_OPENEMS) {
    saveOwnership(TibberOwnershipStore.State.NONE);
    disableConfirmed=false;
   }

   if(pending!=null && elapsed(now,pendingSince)>=config.timeoutSeconds()*1000L) pendingTimedOut=true;

   // A persistent guard outside an uninterrupted takeover
   // must be recovered before another takeover can begin.
   if(zaptec.isTakeoverRecoveryPending()
       && (state!=State.TAKEOVER
           || !wantLocal
           || !valid
           || !restLocalAllowed
           || pendingTimedOut
           || power==null
           || elapsed(now,stateSince)>config.timeoutSeconds()*1000L)) {
    this.takeoverRecoveryRequired=true;
   }

   // Local preparation is valid only for a confirmed,
   // uninterrupted takeover with passive Tibber control.
   if(!this.takeoverRecoveryRequired
       && (state!=State.TAKEOVER
       || !wantLocal
       || !valid
       || !restLocalAllowed
       || !tibberPassive
       || !freshFeedback
       || pending!=null
       || pendingTimedOut
       || power==null
       || (hybrid && base!=Mode.SURPLUS))) {
    zaptec.cancelLocalControlPreparation();
   }
    if(this.configurationMismatch) {
     zaptec.setControlSuspended(true);
     zaptec.setExternalControlActive(true);
     transition(State.FAULT,now,
         "Dependency change requires controlled reinitialization");
    } else if(pendingTimedOut) {
     zaptec.setExternalControlActive(true);
     transition(State.FAULT,now,"Outstanding Tibber command timed out; waiting for completion");
    } else if(!valid
        || (hybrid && base!=Mode.SURPLUS
            && !this.takeoverRecoveryRequired)) {
     zaptec.setExternalControlActive(true);
     transition(State.FAULT,now,"Invalid feedback or Hybrid requires native SURPLUS");
     } else if(this.takeoverRecoveryRequired) {
      zaptec.setControlSuspended(true);
      zaptec.setExternalControlActive(true);

      ess.addPowerConstraintAndValidate(
          "EVSE Handover: max discharge",
          SingleOrAllPhase.ALL,
          Pwr.ACTIVE,
          Relationship.LESS_OR_EQUALS,
          0);
      essConstraintApplied=true;
      blocked=true;
      idleSince=-1;

      transition(State.RETURN,now,"Recovering Zaptec charger limit");

      if(pending!=null || now<retryAt || !freshFeedback
          || !restLocalAllowed || !zaptec.isControlQuiescent()) {
       reason="Waiting for safe Zaptec recovery";
      } else if(!tibberPassive && !"on".equals(status)) {
       reason="Waiting for known Tibber ownership";
      } else if(zaptec.recoverTakeoverGuard("on".equals(status))) {
       zaptec.resetTakeoverGuard();
       this.takeoverRecoveryRequired=false;
       highSince=-1;
       lowSince=-1;
       retryAt=now+15000;
       reason="Zaptec recovery completed; reconciling ownership";
      } else {
       reason="Waiting for charger limit restoration";
      }
     } else if(state==State.OPENEMS
           && healthy
           && "on".equals(status)) {
       // External Tibber activation takes precedence over REST suspension.
       zaptec.setControlSuspended(true);
       zaptec.setExternalControlActive(true);
       highSince=-1;
       disableConfirmed=false;
       saveOwnership(TibberOwnershipStore.State.NONE);
       transition(State.TIBBER,now,"Respect external Tibber activation");
     } else if(!restLocalAllowed
          && config.mode()!=OwnershipMode.TIBBER
         && !(hybrid && restFailoverRequired)) {
      // Preserve ownership and phase watchdog during REST suspension.
      reason="REST communication: "+restState.name();
     } else if(!restLocalAllowed && hybrid && restFailoverRequired
         && state==State.OPENEMS) {
      // REST failover must not depend on physical phase preparation.
      zaptec.setExternalControlActive(true);
      transition(State.RETURN,now,"REST failover: release local control");
     } else if(restLocalAllowed && power==null) {
      zaptec.setExternalControlActive(true);
      transition(State.FAULT,now,"Missing charger power feedback");
     } else if(state==State.OPENEMS
       && restLocalAllowed
       && (!wantLocal || zaptec.isPreparingExternalControl())
       && tibberPassive) {
     zaptec.setControlSuspended(false);
     if(zaptec.prepareExternalControl()) {
      zaptec.setExternalControlActive(true);
      transition(State.RETURN,now,"Three-phase external control prepared");
     } else {
      reason="Preparing three-phase external control";
     }
    } else if(state==State.OPENEMS && (!wantLocal||!tibberPassive)) {
     zaptec.setExternalControlActive(true);
     transition(State.RETURN,now,"Release local control");
    } else if(state!=State.OPENEMS) {
     if(pending!=null || now<retryAt || !freshFeedback) {
      reason="Waiting for Tibber command or feedback";
     } else {
      boolean ambiguous=false;
      boolean waitingForConfirmation=false;

      switch(ownershipState) {
       case DISABLING -> {
        if(disableConfirmed && "off".equals(status)) {
         saveOwnership(TibberOwnershipStore.State.DISABLED_BY_OPENEMS);
         disableConfirmed=false;
        } else if(disableConfirmed && now<disableConfirmationDeadline) {
         waitingForConfirmation=true;
        } else if("off".equals(status)) {
         ambiguous=true;
         disableConfirmed=false;
        } else {
         saveOwnership(TibberOwnershipStore.State.NONE);
         disableConfirmed=false;
        }
       }
       case DISABLED_BY_OPENEMS -> {
        if(disableConfirmed) {
         if("off".equals(status)) {
          disableConfirmed=false;
         } else if(now<disableConfirmationDeadline) {
          waitingForConfirmation=true;
         } else {
          ambiguous=true;
         }
        } else if("on".equals(status)||"suspended".equals(status)) {
         saveOwnership(TibberOwnershipStore.State.NONE);
        }
       }
       case RESTORING -> {
        if("on".equals(status)||"suspended".equals(status)) {
         saveOwnership(TibberOwnershipStore.State.NONE);
        }
       }
       case NONE -> {
        // No outstanding ownership obligation.
       }
      }

      if(ambiguous) {
       transition(State.FAULT,now,"Ambiguous Tibber disable; manual intervention required");
      } else if(waitingForConfirmation) {
       transition(State.TAKEOVER,now,"Waiting for Tibber off confirmation");
      } else {
       State target=wantLocal?State.TAKEOVER:State.RETURN;

       if(state!=target && !(state==State.TIBBER&&!wantLocal)) {
        transition(target,now,"Reconciling ownership");
       }

       if((state==State.TAKEOVER||state==State.RETURN)
           && elapsed(now,stateSince)>config.timeoutSeconds()*1000L) {
        zaptec.cancelLocalControlPreparation();
        if(zaptec.isTakeoverRecoveryPending()) {
         this.takeoverRecoveryRequired=true;
        }
        transition(State.FAULT,now,"Handover timeout");
        retryAt=now+15000;
       } else if(zaptec.isControlQuiescent()) {
         if(wantLocal) {
          // Protect the ESS before any takeover write.
          ess.addPowerConstraintAndValidate(
              "EVSE Handover: max discharge",
              SingleOrAllPhase.ALL,
              Pwr.ACTIVE,
              Relationship.LESS_OR_EQUALS,
              0);
          essConstraintApplied=true;
          blocked=true;
          idleSince=-1;

          if(tibberPassive) {
           if(zaptec.completeTakeoverGuard()) {
            transition(State.OPENEMS,now,
                "Tibber passive and Zaptec takeover completed: "+status);
           } else if(!zaptec.isTakeoverRecoveryPending()) {
            zaptec.prepareTakeoverGuard();
            reason="Preparing charger current guard";
           } else if(zaptec.prepareTakeoverGuard()) {
            reason="Charger guard confirmed; preparing local control";
           } else {
            reason="Waiting for Zaptec takeover completion";
           }
          } else if(zaptec.prepareTakeoverGuard()) {
           // Never disable Tibber before the charger-level
           // zero-current guard has been confirmed.
           saveOwnership(TibberOwnershipStore.State.DISABLING);
           disableConfirmed=false;
           pendingSince=now;
           armSnapshotBarrier(tibber);
           pendingDisable=tibber.disableForHandover();
           pending=pendingDisable;
          } else {
           reason="Waiting for charger zero-current guard";
          }
        } else if(!"off".equals(status)) {
         transition(State.TIBBER,now,"Respect external Tibber state");
        } else if(ownershipState==TibberOwnershipStore.State.DISABLED_BY_OPENEMS
            || ownershipState==TibberOwnershipStore.State.RESTORING) {
         saveOwnership(TibberOwnershipStore.State.RESTORING);
         pendingSince=now;
         armSnapshotBarrier(tibber);
                        pending=tibber.setSmartChargingEnabled(true);
        } else {
         transition(State.TIBBER,now,"Respect manually disabled Tibber");
        }
       }
      }
     }
    }
   if(state!=State.TAKEOVER
       && !this.takeoverRecoveryRequired) {
    zaptec.cancelLocalControlPreparation();
   }

   // Apply constraint before enabling local writes. MINIMUM can import grid power.
   boolean local=state==State.OPENEMS
        && !zaptec.isTakeoverRecoveryPending();
   var evState=params.state();
   boolean finished=evState==EvseSingleState.FINISHED_EV_STOP
       || evState==EvseSingleState.FINISHED_ENERGY_SESSION_LIMIT;
   boolean starting=evState==EvseSingleState.CHARGE_RESUMING
       || evState==EvseSingleState.CHARGING
       || evState==EvseSingleState.PHASE_SWITCH_TO_THREE_PHASE
       || evState==EvseSingleState.PHASE_SWITCH_TO_SINGLE_PHASE;
   var lastEntry=params.history().getLastEntriesSince(
       componentManager.getClock().instant().minusSeconds(10)).stream().findFirst().orElse(null);
   boolean requested=lastEntry!=null && lastEntry.setPoint()>0 && lastEntry.isReadyForCharging();
   boolean gridMode=measuredCharging && !"Zero".equalsIgnoreCase(actual)
       ? "Force".equalsIgnoreCase(actual)||"Minimum".equalsIgnoreCase(actual)
       : base==Mode.FORCE||base==Mode.MINIMUM;
   boolean localCharging=measuredCharging || (connected && !finished && (starting || requested));
   // A due schedule must block discharge before the first local write.
   boolean scheduledGridLock=scheduleTakeover
       && (state==State.TAKEOVER || state==State.OPENEMS);
   boolean actualGridMode="Force".equalsIgnoreCase(actual)||"Minimum".equalsIgnoreCase(actual);
   boolean lock=this.configurationMismatch || !restLocalAllowed || power==null
       || state==State.TAKEOVER
        || zaptec.isTakeoverRecoveryPending()
        || this.takeoverRecoveryRequired
        || scheduledGridLock || (local
       ? (gridMode || actualGridMode) && localCharging : externalCharging);
   idleSince=lock?-1:(idleSince<0?now:idleSince);
   blocked=lock||(blocked&&elapsed(now,idleSince)<config.batteryReleaseSeconds()*1000L);
   if(blocked && !essConstraintApplied) ess.addPowerConstraintAndValidate("EVSE Handover: max discharge",SingleOrAllPhase.ALL,Pwr.ACTIVE,Relationship.LESS_OR_EQUALS,0);
   if(local && restLocalAllowed) {
     zaptec.setExternalControlActive(false);
     zaptec.setControlSuspended(false);
    }
   publish(ControllerEvseHandover.ChannelId.ACTIVE_OWNER,local?"OPENEMS":state==State.TIBBER?"TIBBER":"NONE");
   publish(ControllerEvseHandover.ChannelId.HANDOVER_STATE,state.name()); publish(ControllerEvseHandover.ChannelId.HANDOVER_REASON,reason);
   publish(ControllerEvseHandover.ChannelId.ESS_DISCHARGE_BLOCKED,blocked); publish(ControllerEvseHandover.ChannelId.HANDOVER_FAILED,state==State.FAULT);
  } catch(OpenemsNamedException|RuntimeException e) {
   if(zaptec!=null) {
     zaptec.cancelLocalControlPreparation();
     zaptec.setControlSuspended(true);
     zaptec.setExternalControlActive(true);
    }
    transition(State.FAULT,now,
        e instanceof UncheckedIOException
            ? "Ownership storage error"
            : "Dependency or constraint error");
   publish(ControllerEvseHandover.ChannelId.HANDOVER_STATE,state.name());
   publish(ControllerEvseHandover.ChannelId.HANDOVER_REASON,reason);
   publish(ControllerEvseHandover.ChannelId.HANDOVER_FAILED,true); publish(ControllerEvseHandover.ChannelId.ACTIVE_OWNER,"NONE");
   throw e;
  }
 }
}
