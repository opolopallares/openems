package io.openems.edge.controller.evse.handover;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.concurrent.CompletableFuture;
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
import io.openems.edge.controller.evse.single.ControllerEvseSingle;
import io.openems.edge.controller.evse.single.Mode;
import io.openems.edge.ess.api.ManagedSymmetricEss;
import io.openems.edge.ess.api.HybridEss;
import io.openems.edge.ess.power.api.Pwr;
import io.openems.edge.ess.power.api.Relationship;
import io.openems.edge.evse.chargepoint.zaptec.EvseChargePointZaptec;
import io.openems.edge.tibber.smartcharging.TibberSmartCharging;

@Designate(ocd=Config.class, factory=true)
@Component(name="Controller.Evse.Handover", immediate=true, configurationPolicy=ConfigurationPolicy.REQUIRE)
public class ControllerEvseHandoverImpl extends AbstractOpenemsComponent implements ControllerEvseHandover, Controller, OpenemsComponent {
 private enum State { START, TIBBER, TAKEOVER, OPENEMS, RETURN, FAULT }
 @Reference private ComponentManager componentManager;
 @Reference private Sum sum;
 private Config config;
 private EvseChargePointZaptec zaptec;
 private State state=State.START;
 private long stateSince, highSince=-1, lowSince=-1, idleSince=-1, retryAt;
 private CompletableFuture<?> pending;
 private CompletableFuture<TibberSmartCharging.DisableResult> pendingDisable;
 private boolean blocked=false;
 private long pendingSince;
 private boolean pendingTimedOut;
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
 @Override @Deactivate protected synchronized void deactivate() {
  if (this.zaptec!=null) this.zaptec.setExternalControlActive(true);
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
  long now=System.nanoTime()/1_000_000L;
  if(stateSince==0) stateSince=now;
  try {
  zaptec=componentManager.getComponent(config.zaptec_id());
  // Default to passive before resolving other dependencies, except established local ownership.
  if(state!=State.OPENEMS) zaptec.setExternalControlActive(true);
   TibberSmartCharging tibber=componentManager.getComponent(config.tibber_id());
    initializeOwnership(tibber);
   ControllerEvseSingle evse=componentManager.getComponent(config.evse_id());
   ManagedSymmetricEss ess=componentManager.getComponent(config.ess_id());
   String status=(String)tibber.channel(TibberSmartCharging.ChannelId.SMART_CHARGING_STATUS).value().get();
   Boolean comm=(Boolean)tibber.channel(TibberSmartCharging.ChannelId.COMMUNICATION_FAILED).value().get();
   String charging=(String)tibber.channel(TibberSmartCharging.ChannelId.CHARGING_STATUS).value().get();
   Boolean api=(Boolean)zaptec.channel(EvseChargePointZaptec.ChannelId.API_CONNECTED).value().get();
   Integer power=zaptec.getActivePower().get();
   Integer grid=sum.getGridActivePower().get();
   Integer battery=ess instanceof HybridEss h?h.getDcDischargePower().get():ess.getActivePower().get();
   Integer surplus=power==null||grid==null||battery==null?null:power-grid-battery;
   publish(ControllerEvseHandover.ChannelId.AVAILABLE_PV_SURPLUS,surplus);
   var params=evse.getParams();
   Mode base=params.mode();
   String actual=evse.channel(ControllerEvseSingle.ChannelId.ACTUAL_MODE).value().asOptionString();
   boolean healthy=tibber.isEnabled() && Boolean.FALSE.equals(comm) && ("on".equals(status)||"off".equals(status)||"suspended".equals(status));
   boolean valid=healthy && Boolean.TRUE.equals(api) && power!=null && evse.isEnabled() && zaptec.isEnabled() && ess.isEnabled() && config.takeoverPower()>config.releasePower() && config.releasePower()>=0 && config.timeoutSeconds()>0;
   boolean measuredCharging=power!=null && power>config.chargingThreshold();
   boolean connected=params.combinedAbilities().chargePointAbilities().isEvConnected();
   boolean externalCharging=measuredCharging || (healthy && connected && "charging".equalsIgnoreCase(charging));
   boolean high=surplus!=null&&surplus>=config.takeoverPower()&&!externalCharging&&connected;
   boolean low=surplus==null||surplus<config.releasePower();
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
   boolean tibberSuspended = "suspended".equals(status);
    boolean wantLocal=config.mode()==OwnershipMode.OPENEMS
       || (hybrid && !tibberSuspended && base==Mode.SURPLUS && connected
           && (scheduleTakeover || minimumOwnership || pvTakeover));
   if(pending!=null && pending.isDone()) {
    if(pending.isCompletedExceptionally() || pending.isCancelled()) {
      retryAt=now+15000;
      disableConfirmed=false;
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
         highSince=-1;
         transition(State.TIBBER,now,"Respect Tibber suspension");
        }
       }
      }
     }
    pending=null;
     pendingDisable=null;
    pendingTimedOut=false;
   }
   if(pending!=null && elapsed(now,pendingSince)>=config.timeoutSeconds()*1000L) pendingTimedOut=true;
    if(pendingTimedOut) {
     zaptec.setExternalControlActive(true);
     transition(State.FAULT,now,"Outstanding Tibber command timed out; waiting for completion");
    } else if(!valid || (hybrid&&base!=Mode.SURPLUS)) {
     zaptec.setExternalControlActive(true);
     transition(State.FAULT,now,"Invalid feedback or Hybrid requires native SURPLUS");
    } else if(state==State.OPENEMS
       && (!wantLocal || zaptec.isPreparingExternalControl())
       && "off".equals(status)) {
     if(zaptec.prepareExternalControl()) {
      zaptec.setExternalControlActive(true);
      transition(State.RETURN,now,"Three-phase external control prepared");
     } else {
      reason="Preparing three-phase external control";
     }
    } else if(state==State.OPENEMS && (!wantLocal||!"off".equals(status))) {
     zaptec.setExternalControlActive(true);
     transition(State.RETURN,now,"Release local control");
    } else if(state!=State.OPENEMS) {
     if(pending!=null || now<retryAt) {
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
        transition(State.FAULT,now,"Handover timeout");
        retryAt=now+15000;
       } else if(zaptec.isControlQuiescent()) {
        if(wantLocal) {
         if("off".equals(status)) {
          transition(State.OPENEMS,now,"Tibber off confirmed");
         } else {
          saveOwnership(TibberOwnershipStore.State.DISABLING);
          disableConfirmed=false;
          pendingSince=now;
          pendingDisable=tibber.disableForHandover();
          pending=pendingDisable;
         }
        } else if(!"off".equals(status)) {
         transition(State.TIBBER,now,"Respect external Tibber state");
        } else if(ownershipState==TibberOwnershipStore.State.DISABLED_BY_OPENEMS
            || ownershipState==TibberOwnershipStore.State.RESTORING) {
         saveOwnership(TibberOwnershipStore.State.RESTORING);
         pendingSince=now;
         pending=tibber.setSmartChargingEnabled(true);
        } else {
         transition(State.TIBBER,now,"Respect manually disabled Tibber");
        }
       }
      }
     }
    }
   // Apply constraint before enabling local writes. MINIMUM can import grid power.
   boolean local=state==State.OPENEMS;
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
   boolean lock=scheduledGridLock || (local
       ? (gridMode || actualGridMode) && localCharging : externalCharging);
   idleSince=lock?-1:(idleSince<0?now:idleSince);
   blocked=lock||(blocked&&elapsed(now,idleSince)<config.batteryReleaseSeconds()*1000L);
   if(blocked) ess.addPowerConstraintAndValidate("EVSE Handover: max discharge",SingleOrAllPhase.ALL,Pwr.ACTIVE,Relationship.LESS_OR_EQUALS,0);
   if(local) zaptec.setExternalControlActive(false);
   publish(ControllerEvseHandover.ChannelId.ACTIVE_OWNER,local?"OPENEMS":state==State.TIBBER?"TIBBER":"NONE");
   publish(ControllerEvseHandover.ChannelId.HANDOVER_STATE,state.name()); publish(ControllerEvseHandover.ChannelId.HANDOVER_REASON,reason);
   publish(ControllerEvseHandover.ChannelId.ESS_DISCHARGE_BLOCKED,blocked); publish(ControllerEvseHandover.ChannelId.HANDOVER_FAILED,state==State.FAULT);
  } catch(OpenemsNamedException|RuntimeException e) {
   if(zaptec!=null) zaptec.setExternalControlActive(true); transition(State.FAULT,now,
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
