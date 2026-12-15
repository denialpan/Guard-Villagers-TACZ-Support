package com.ddd.guardvillagerstaczsupport;

import com.tacz.guns.api.DefaultAssets;
import com.tacz.guns.api.entity.IGunOperator;
import com.tacz.guns.api.entity.ShootResult;
import com.tacz.guns.api.item.IAmmo;
import com.tacz.guns.api.item.IAmmoBox;
import com.tacz.guns.api.item.IGun;
import com.tacz.guns.api.item.builder.AmmoItemBuilder;
import com.tacz.guns.api.item.gun.FireMode;
import com.tacz.guns.config.sync.SyncConfig;
import com.tacz.guns.resource.CommonAssetsManager;
import com.tacz.guns.resource.index.CommonGunIndex;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.Container;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.items.IItemHandler;
import tallestegg.guardvillagers.common.entities.Guard;

import java.lang.reflect.Method;
import java.util.EnumSet;
import java.util.Set;

public class TaczGunAttackGoal extends Goal {
    private static final int FAILED_ATTACK_RETRY_TICKS = 2;
    private static final int TIMED_OUT_CONTAINER_SKIP_TICKS = 400;
    private static final int GUARD_OFFHAND_INVENTORY_SLOT = 4;
    private static final double AMMO_CONTAINER_REACH_SQR = 4.0D;
    private static final int FRIENDLY_FIRE_REPOSITION_RADIUS = 3;
    private static final int BLOCKED_VIEW_REPOSITION_RADIUS = 5;
    private static final int BLOCKED_VIEW_REPOSITION_ATTEMPTS = 16;
    private static final Set<ResourceLocation> TACZ_AMMO_STORAGE_BLOCK_IDS = Set.of(
            ResourceLocation.fromNamespaceAndPath("tacz", "ammo_storage"),
            ResourceLocation.fromNamespaceAndPath("tacz", "ammo_storage_gold"),
            ResourceLocation.fromNamespaceAndPath("tacz", "ammo_storage_diamond"));

    private final Guard guard;
    private int attackTime;
    private int ammoSearchCooldown;
    private int foodSearchCooldown;
    private int ammoSourceTravelTicks;
    private int foodSourceTravelTicks;
    private int timedOutAmmoContainerSkipTicks;
    private int timedOutFoodContainerSkipTicks;
    private boolean yieldToDefaultNoAmmoBehavior;
    private BlockPos ammoSourcePos;
    private BlockPos cachedAmmoContainerPos;
    private BlockPos foodSourcePos;
    private BlockPos cachedFoodContainerPos;
    private BlockPos timedOutAmmoContainerPos;
    private BlockPos timedOutFoodContainerPos;
    private int repositionAttemptOffset;

    public TaczGunAttackGoal(Guard guard) {
        this.guard = guard;
        this.setFlags(EnumSet.of(Flag.MOVE, Flag.LOOK));
    }

    @Override
    public boolean canUse() {
        if (this.guard.isEating() || this.guard.isBlocking() || !this.isHoldingTaczGun()) {
            this.yieldToDefaultNoAmmoBehavior = false;
            return false;
        }

        ItemStack gunStack = this.guard.getMainHandItem();
        if (this.yieldToDefaultNoAmmoBehavior) {
            if (!this.needsAmmoResupply(gunStack)) {
                this.yieldToDefaultNoAmmoBehavior = false;
            } else if (this.shouldSeekFood(gunStack)) {
                this.yieldToDefaultNoAmmoBehavior = false;
            } else if (this.ammoSearchCooldown > 0) {
                --this.ammoSearchCooldown;
                return false;
            } else {
                this.yieldToDefaultNoAmmoBehavior = false;
            }
        }

        return this.guard.getTarget() != null
                || this.needsAmmoResupply(gunStack)
                || this.hasIncompatibleOffhandAmmo(gunStack)
                || this.shouldSeekFood(gunStack);
    }

    @Override
    public boolean canContinueToUse() {
        return this.ammoSourcePos != null
                || this.foodSourcePos != null
                || (!this.yieldToDefaultNoAmmoBehavior && this.canUse());
    }

    @Override
    public boolean requiresUpdateEveryTick() {
        return true;
    }

    @Override
    public void start() {
        this.attackTime = 0;
        this.drawCurrentGun();
    }

    @Override
    public void stop() {
        this.attackTime = 0;
        this.ammoSourcePos = null;
        this.foodSourcePos = null;
        this.ammoSourceTravelTicks = 0;
        this.foodSourceTravelTicks = 0;
        this.foodSearchCooldown = 0;
        IGunOperator.fromLivingEntity(this.guard).aim(false);
    }

    @Override
    public void tick() {
        this.tickTimedOutContainerSkips();
        ItemStack gunStack = this.guard.getMainHandItem();
        if (this.hasIncompatibleOffhandAmmo(gunStack)) {
            IGunOperator.fromLivingEntity(this.guard).aim(false);
            this.clearIncompatibleOffhandAmmo(gunStack);
            this.tryStartAmmoResupply(gunStack);
            if (this.ammoSourcePos != null) {
                this.tickAmmoResupply(gunStack);
            }
            return;
        }

        if (this.foodSourcePos != null) {
            IGunOperator.fromLivingEntity(this.guard).aim(false);
            this.tickFoodResupply();
            return;
        }

        if (this.shouldSeekFood(gunStack)) {
            IGunOperator.fromLivingEntity(this.guard).aim(false);
            if (this.cachedFoodContainerPos != null && this.isCachedFoodContainerUsable()) {
                this.foodSourcePos = this.cachedFoodContainerPos;
                this.foodSourceTravelTicks = 0;
            } else if (this.cachedFoodContainerPos != null) {
                this.cachedFoodContainerPos = null;
                this.foodSearchCooldown = 0;
            }

            if (this.foodSourcePos != null) {
                this.tickFoodResupply();
                return;
            }

            if (this.foodSearchCooldown > 0) {
                --this.foodSearchCooldown;
            } else {
                this.foodSourcePos = this.findNearestVanillaFoodContainer();
                if (this.foodSourcePos != null) {
                    this.cachedFoodContainerPos = this.foodSourcePos;
                    this.foodSourceTravelTicks = 0;
                } else {
                    this.foodSearchCooldown = Config.FOOD_SEARCH_COOLDOWN_TICKS.get();
                }
            }

            if (this.foodSourcePos != null) {
                this.tickFoodResupply();
                return;
            }

            this.tryStartAmmoResupply(gunStack);
            if (this.ammoSourcePos != null) {
                this.tickAmmoResupply(gunStack);
                return;
            }
        }

        if (this.ammoSourcePos != null) {
            IGunOperator.fromLivingEntity(this.guard).aim(false);
            this.tickAmmoResupply(gunStack);
            return;
        }

        if (this.needsAmmoResupply(gunStack)) {
            IGunOperator.fromLivingEntity(this.guard).aim(false);
            this.tryStartAmmoResupply(gunStack);
            if (this.ammoSourcePos != null) {
                this.tickAmmoResupply(gunStack);
            } else {
                this.enterDefaultNoAmmoBehavior();
            }
            return;
        }

        this.yieldToDefaultNoAmmoBehavior = false;
        this.foodSourcePos = null;
        this.foodSearchCooldown = 0;
        LivingEntity target = this.guard.getTarget();
        if (target == null) {
            IGunOperator.fromLivingEntity(this.guard).aim(false);
            return;
        }

        this.guard.getLookControl().setLookAt(target, 30.0F, 30.0F);
        this.guard.lookAt(target, 30.0F, 30.0F);
        this.aimAt(target);
        IGunOperator operator = IGunOperator.fromLivingEntity(this.guard);

        double distanceSqr = this.guard.distanceToSqr(target);
        boolean canSee = this.guard.getSensing().hasLineOfSight(target);
        double attackRangeSqr = this.defaultAttackRangeSqr();
        boolean readyToFire = canSee && distanceSqr <= attackRangeSqr;
        operator.aim(readyToFire);

        if (distanceSqr > attackRangeSqr * 0.75D) {
            this.guard.getNavigation().moveTo(target, 0.8D);
        } else {
            this.guard.getNavigation().stop();
            this.guard.getMoveControl().strafe(0.0F, 0.0F);
        }

        if (this.attackTime > 0) {
            --this.attackTime;
        }

        if (!canSee) {
            if (this.isViewBlockedByBlocks(target)) {
                this.repositionShooterAroundBlockedView(target);
                this.attackTime = FAILED_ATTACK_RETRY_TICKS;
            }
            return;
        }

        if (this.attackTime > 0 || distanceSqr > attackRangeSqr) {
            return;
        }

        if (this.hasPassiveEntityInLineOfFire(target)) {
            this.repositionShooterAroundLineOfFire(target);
            this.attackTime = FAILED_ATTACK_RETRY_TICKS;
            return;
        }

        if (operator.getSynDrawCoolDown() > 0L) {
            return;
        }

        if (!this.isFullAuto(gunStack) && operator.getSynShootCoolDown() > 0L) {
            return;
        }

        if (!this.prepareGunForSimpleNpcUse(gunStack)) {
            this.tryStartAmmoResupply(gunStack);
            if (this.ammoSourcePos == null) {
                this.enterDefaultNoAmmoBehavior();
            }
            return;
        }

        ShootResult result = operator.shoot(this.guard::getXRot, this.guard::getYRot);
        if (result == ShootResult.NOT_DRAW || result == ShootResult.IS_DRAWING) {
            this.drawCurrentGun();
        } else if (result == ShootResult.NEED_BOLT) {
            operator.bolt();
        } else if (result == ShootResult.NO_AMMO) {
            this.clearLoadedAmmoState(gunStack);
            this.tryStartAmmoResupply(gunStack);
            if (this.ammoSourcePos == null) {
                this.enterDefaultNoAmmoBehavior();
            }
        }

        this.attackTime = result == ShootResult.SUCCESS ? this.getPostShotDelayTicks(gunStack) : 0;
    }

    private boolean isHoldingTaczGun() {
        return IGun.getIGunOrNull(this.guard.getMainHandItem()) != null;
    }

    private boolean isFullAuto(ItemStack gunStack) {
        IGun gun = IGun.getIGunOrNull(gunStack);
        return gun != null && gun.getFireMode(gunStack) == FireMode.AUTO;
    }

    private int getPostShotDelayTicks(ItemStack gunStack) {
        if (this.isFullAuto(gunStack)) {
            return 0;
        }

        IGun gun = IGun.getIGunOrNull(gunStack);
        if (gun == null) {
            return FAILED_ATTACK_RETRY_TICKS;
        }

        int rpm = gun.getRPM(gunStack);
        if (rpm <= 0) {
            return FAILED_ATTACK_RETRY_TICKS;
        }

        return Math.max(1, (int)Math.ceil(1200.0D / (double)rpm));
    }

    private double defaultAttackRangeSqr() {
        double attackRange = Config.DEFAULT_ATTACK_RANGE.get();
        return attackRange * attackRange;
    }

    private double friendlyFireWidth() {
        return Config.FRIENDLY_FIRE_WIDTH.get();
    }

    private void drawCurrentGun() {
        IGunOperator.fromLivingEntity(this.guard).draw(this.guard::getMainHandItem);
    }

    private boolean needsAmmoResupply(ItemStack gunStack) {
        IGun gun = IGun.getIGunOrNull(gunStack);
        if (gun == null) {
            return false;
        }

        boolean hasLoadedRound = this.hasLoadedAmmo(gun, gunStack);
        return !hasLoadedRound && !this.guardInventoryHasCompatibleAmmo(gunStack);
    }

    private boolean guardInventoryHasCompatibleAmmo(ItemStack gunStack) {
        for (int slot = 0; slot < this.guard.guardInventory.getContainerSize(); ++slot) {
            ItemStack stack = this.guard.guardInventory.getItem(slot);
            if (stack.isEmpty()) {
                continue;
            }

            IAmmo ammo = IAmmo.getIAmmoOrNull(stack);
            if (ammo != null && ammo.isAmmoOfGun(gunStack, stack)) {
                return true;
            }

            IAmmoBox ammoBox = stack.getItem() instanceof IAmmoBox box ? box : null;
            if (ammoBox != null && ammoBox.isAmmoBoxOfGun(gunStack, stack)
                    && (ammoBox.isCreative(stack) || ammoBox.isAllTypeCreative(stack) || ammoBox.getAmmoCount(stack) > 0)) {
                return true;
            }
        }

        return false;
    }

    private boolean prepareGunForSimpleNpcUse(ItemStack gunStack) {
        IGun gun = IGun.getIGunOrNull(gunStack);
        if (gun == null) {
            return false;
        }

        boolean hasLoadedRound = this.hasLoadedAmmo(gun, gunStack);
        if (hasLoadedRound) {
            return true;
        }

        int ammoToLoad = this.getReloadAmount(gun, gunStack);
        int consumedAmmo = this.consumeCompatibleAmmo(gunStack, ammoToLoad);
        if (consumedAmmo <= 0) {
            return false;
        }

        gun.setCurrentAmmoCount(gunStack, consumedAmmo);
        gun.setBulletInBarrel(gunStack, true);
        return true;
    }

    private int getReloadAmount(IGun gun, ItemStack gunStack) {
        int magazineSize = this.getMagazineSize(gun, gunStack);
        int currentAmmo = Math.max(0, gun.getCurrentAmmoCount(gunStack));
        int reloadAmount = magazineSize - currentAmmo;
        return Math.max(1, reloadAmount);
    }

    private int getMagazineSize(IGun gun, ItemStack gunStack) {
        try {
            ResourceLocation gunId = gun.getGunId(gunStack);
            CommonGunIndex gunIndex = gunId != null ? CommonAssetsManager.get().getGunIndex(gunId) : null;
            if (gunIndex != null && gunIndex.getGunData() != null && gunIndex.getGunData().getAmmoAmount() > 0) {
                return gunIndex.getGunData().getAmmoAmount();
            }
        } catch (Exception exception) {
            GuardVillagersTACZSupport.LOGGER.warn("Could not resolve TACZ magazine size for guard weapon", exception);
        }

        return 1;
    }

    private boolean hasLoadedAmmo(IGun gun, ItemStack gunStack) {
        return gun.hasBulletInBarrel(gunStack) || gun.getCurrentAmmoCount(gunStack) > 0;
    }

    private void clearLoadedAmmoState(ItemStack gunStack) {
        IGun gun = IGun.getIGunOrNull(gunStack);
        if (gun != null) {
            gun.setCurrentAmmoCount(gunStack, 0);
            gun.setBulletInBarrel(gunStack, false);
        }
    }

    private int consumeCompatibleAmmo(ItemStack gunStack, int amountToConsume) {
        int remaining = amountToConsume;
        remaining = this.consumeCompatibleAmmoFromSlot(gunStack, GUARD_OFFHAND_INVENTORY_SLOT, remaining);
        for (int slot = 0; slot < this.guard.guardInventory.getContainerSize() && remaining > 0; ++slot) {
            if (slot == GUARD_OFFHAND_INVENTORY_SLOT) {
                continue;
            }

            remaining = this.consumeCompatibleAmmoFromSlot(gunStack, slot, remaining);
        }

        return amountToConsume - remaining;
    }

    private int consumeCompatibleAmmoFromSlot(ItemStack gunStack, int slot, int remaining) {
        if (remaining <= 0 || slot < 0 || slot >= this.guard.guardInventory.getContainerSize()) {
            return remaining;
        }

        ItemStack stack = this.guard.guardInventory.getItem(slot);
        if (stack.isEmpty()) {
            return remaining;
        }

        IAmmo ammo = IAmmo.getIAmmoOrNull(stack);
        if (ammo != null && ammo.isAmmoOfGun(gunStack, stack)) {
            int consumed = Math.min(remaining, stack.getCount());
            this.guard.guardInventory.removeItem(slot, consumed);
            this.guard.guardInventory.setChanged();
            return remaining - consumed;
        }

        IAmmoBox ammoBox = stack.getItem() instanceof IAmmoBox box ? box : null;
        if (ammoBox != null && ammoBox.isAmmoBoxOfGun(gunStack, stack)
                && (ammoBox.isCreative(stack) || ammoBox.isAllTypeCreative(stack) || ammoBox.getAmmoCount(stack) > 0)) {
            if (ammoBox.isCreative(stack) || ammoBox.isAllTypeCreative(stack)) {
                return 0;
            }

            int consumed = Math.min(remaining, ammoBox.getAmmoCount(stack));
            int remainingAmmo = ammoBox.getAmmoCount(stack) - consumed;
            ammoBox.setAmmoCount(stack, remainingAmmo);
            if (remainingAmmo <= 0) {
                ammoBox.setAmmoId(stack, DefaultAssets.EMPTY_AMMO_ID);
            }
            this.guard.guardInventory.setChanged();
            return remaining - consumed;
        }

        return remaining;
    }

    private void tryStartAmmoResupply(ItemStack gunStack) {
        this.clearIncompatibleOffhandAmmo(gunStack);

        if (this.cachedAmmoContainerPos != null) {
            if (this.isCachedAmmoContainerUsable(gunStack)) {
                this.ammoSourcePos = this.cachedAmmoContainerPos;
                this.ammoSourceTravelTicks = 0;
                return;
            }

            this.cachedAmmoContainerPos = null;
            this.ammoSearchCooldown = 0;
        }

        if (this.ammoSearchCooldown > 0) {
            --this.ammoSearchCooldown;
            return;
        }

        this.ammoSourcePos = this.findNearestVanillaAmmoContainer(gunStack);
        if (this.ammoSourcePos != null) {
            this.cachedAmmoContainerPos = this.ammoSourcePos;
            this.ammoSourceTravelTicks = 0;
        }

        if (this.ammoSourcePos == null) {
            this.ammoSearchCooldown = Config.AMMO_SEARCH_COOLDOWN_TICKS.get();
        }
    }

    private void enterDefaultNoAmmoBehavior() {
        this.yieldToDefaultNoAmmoBehavior = true;
        IGunOperator.fromLivingEntity(this.guard).aim(false);
        this.guard.getNavigation().stop();
    }

    private boolean shouldSeekFood(ItemStack gunStack) {
        return this.guard.getHealth() < Config.LOW_FOOD_HEALTH_THRESHOLD.get()
                && this.guard.getHealth() < this.guard.getMaxHealth()
                && (this.guard.getTarget() == null || !this.guardInventoryHasCompatibleAmmo(gunStack));
    }

    private BlockPos findNearestVanillaFoodContainer() {
        BlockPos guardPos = this.guard.blockPosition();
        BlockPos nearest = null;
        double nearestDistance = Double.MAX_VALUE;
        int foodSearchRadius = Config.FOOD_SEARCH_RADIUS.get();

        for (BlockPos pos : BlockPos.withinManhattan(guardPos, foodSearchRadius, foodSearchRadius, foodSearchRadius)) {
            if (pos.distSqr(guardPos) > foodSearchRadius * foodSearchRadius) {
                continue;
            }

            BlockEntity blockEntity = this.guard.level().getBlockEntity(pos);
            if (!this.blockEntityHasFood(blockEntity, pos)) {
                continue;
            }

            if (this.isTimedOutFoodContainer(pos)) {
                continue;
            }

            double distance = pos.distSqr(guardPos);
            if (distance < nearestDistance) {
                nearestDistance = distance;
                nearest = pos.immutable();
            }
        }

        return nearest;
    }

    private boolean isCachedFoodContainerUsable() {
        int foodSearchRadius = Config.FOOD_SEARCH_RADIUS.get();
        if (this.cachedFoodContainerPos.distSqr(this.guard.blockPosition()) > foodSearchRadius * foodSearchRadius) {
            return false;
        }

        BlockEntity blockEntity = this.guard.level().getBlockEntity(this.cachedFoodContainerPos);
        return this.blockEntityHasFood(blockEntity, this.cachedFoodContainerPos)
                && !this.isTimedOutFoodContainer(this.cachedFoodContainerPos);
    }

    private boolean blockEntityHasFood(BlockEntity blockEntity, BlockPos pos) {
        if (!this.isSearchableStorageBlockEntity(blockEntity, pos)) {
            return false;
        }

        if (blockEntity instanceof Container container && this.containerHasFood(container)) {
            return true;
        }

        IItemHandler itemHandler = this.getItemHandler(blockEntity, pos);
        return itemHandler != null && this.itemHandlerHasFood(itemHandler);
    }

    private boolean containerHasFood(Container container) {
        for (int slot = 0; slot < container.getContainerSize(); ++slot) {
            if (this.isFood(container.getItem(slot))) {
                return true;
            }
        }

        return false;
    }

    private boolean itemHandlerHasFood(IItemHandler itemHandler) {
        for (int slot = 0; slot < itemHandler.getSlots(); ++slot) {
            if (this.isFood(itemHandler.getStackInSlot(slot))) {
                return true;
            }
        }

        return false;
    }

    private void tickFoodResupply() {
        BlockEntity blockEntity = this.guard.level().getBlockEntity(this.foodSourcePos);
        if (!this.blockEntityHasFood(blockEntity, this.foodSourcePos)) {
            if (this.foodSourcePos.equals(this.cachedFoodContainerPos)) {
                this.cachedFoodContainerPos = null;
            }
            this.foodSourcePos = null;
            this.foodSourceTravelTicks = 0;
            return;
        }

        if (this.guard.distanceToSqr(this.foodSourcePos.getX() + 0.5D, this.foodSourcePos.getY() + 0.5D, this.foodSourcePos.getZ() + 0.5D) > AMMO_CONTAINER_REACH_SQR) {
            if (++this.foodSourceTravelTicks >= Config.CONTAINER_REACH_TIMEOUT_TICKS.get()) {
                this.markFoodContainerTimedOut(this.foodSourcePos);
                return;
            }

            this.guard.getNavigation().moveTo(this.foodSourcePos.getX() + 0.5D, this.foodSourcePos.getY(), this.foodSourcePos.getZ() + 0.5D, 0.8D);
            return;
        }

        this.foodSourceTravelTicks = 0;
        this.guard.getNavigation().stop();
        this.consumeOneFoodFromBlockEntity(blockEntity, this.foodSourcePos);
        if (this.blockEntityHasFood(blockEntity, this.foodSourcePos)) {
            this.cachedFoodContainerPos = this.foodSourcePos;
        } else if (this.foodSourcePos.equals(this.cachedFoodContainerPos)) {
            this.cachedFoodContainerPos = null;
        }
        this.foodSourcePos = null;
    }

    private void consumeOneFoodFromBlockEntity(BlockEntity blockEntity, BlockPos pos) {
        if (blockEntity instanceof Container container && this.containerHasFood(container)) {
            this.consumeOneFoodFromContainer(container);
            return;
        }

        IItemHandler itemHandler = this.getItemHandler(blockEntity, pos);
        if (itemHandler != null) {
            this.consumeOneFoodFromItemHandler(blockEntity, itemHandler);
        }
    }

    private void consumeOneFoodFromContainer(Container container) {
        for (int slot = 0; slot < container.getContainerSize(); ++slot) {
            ItemStack stack = container.getItem(slot);
            if (!this.isFood(stack)) {
                continue;
            }

            ItemStack food = container.removeItem(slot, 1);
            FoodProperties foodProperties = food.getFoodProperties(this.guard);
            float nutrition = foodProperties != null ? (float)foodProperties.nutrition() : 1.0F;
            this.guard.heal(2.0F * nutrition);
            this.guard.gameEvent(GameEvent.EAT);

            if (foodProperties != null && foodProperties.usingConvertsTo().isPresent()) {
                this.returnToContainer(container, slot, foodProperties.usingConvertsTo().get().copy());
            }

            container.setChanged();
            return;
        }
    }

    private void consumeOneFoodFromItemHandler(BlockEntity blockEntity, IItemHandler itemHandler) {
        for (int slot = 0; slot < itemHandler.getSlots(); ++slot) {
            ItemStack stack = itemHandler.getStackInSlot(slot);
            if (!this.isFood(stack)) {
                continue;
            }

            ItemStack food = itemHandler.extractItem(slot, 1, false);
            if (food.isEmpty()) {
                continue;
            }

            FoodProperties foodProperties = food.getFoodProperties(this.guard);
            float nutrition = foodProperties != null ? (float)foodProperties.nutrition() : 1.0F;
            this.guard.heal(2.0F * nutrition);
            this.guard.gameEvent(GameEvent.EAT);

            if (foodProperties != null && foodProperties.usingConvertsTo().isPresent()) {
                ItemStack leftover = this.returnToItemHandler(itemHandler, slot, foodProperties.usingConvertsTo().get().copy());
                if (!leftover.isEmpty()) {
                    this.dropStack(leftover);
                }
            }

            blockEntity.setChanged();
            return;
        }
    }

    private boolean isFood(ItemStack stack) {
        return !stack.isEmpty() && stack.getFoodProperties(this.guard) != null;
    }

    private BlockPos findNearestVanillaAmmoContainer(ItemStack gunStack) {
        BlockPos guardPos = this.guard.blockPosition();
        BlockPos nearest = null;
        double nearestDistance = Double.MAX_VALUE;
        int ammoSearchRadius = Config.AMMO_SEARCH_RADIUS.get();

        for (BlockPos pos : BlockPos.withinManhattan(guardPos, ammoSearchRadius, ammoSearchRadius, ammoSearchRadius)) {
            if (pos.distSqr(guardPos) > ammoSearchRadius * ammoSearchRadius) {
                continue;
            }

            BlockEntity blockEntity = this.guard.level().getBlockEntity(pos);
            if (!this.blockEntityHasCompatibleAmmo(blockEntity, pos, gunStack)) {
                continue;
            }

            if (this.isTimedOutAmmoContainer(pos)) {
                continue;
            }

            double distance = pos.distSqr(guardPos);
            if (distance < nearestDistance) {
                nearestDistance = distance;
                nearest = pos.immutable();
            }
        }

        return nearest;
    }

    private boolean isCachedAmmoContainerUsable(ItemStack gunStack) {
        int ammoSearchRadius = Config.AMMO_SEARCH_RADIUS.get();
        if (this.cachedAmmoContainerPos.distSqr(this.guard.blockPosition()) > ammoSearchRadius * ammoSearchRadius) {
            return false;
        }

        BlockEntity blockEntity = this.guard.level().getBlockEntity(this.cachedAmmoContainerPos);
        return this.blockEntityHasCompatibleAmmo(blockEntity, this.cachedAmmoContainerPos, gunStack)
                && !this.isTimedOutAmmoContainer(this.cachedAmmoContainerPos);
    }

    private boolean isTimedOutAmmoContainer(BlockPos pos) {
        return this.timedOutAmmoContainerSkipTicks > 0
                && this.timedOutAmmoContainerPos != null
                && this.timedOutAmmoContainerPos.equals(pos);
    }

    private boolean isTimedOutFoodContainer(BlockPos pos) {
        return this.timedOutFoodContainerSkipTicks > 0
                && this.timedOutFoodContainerPos != null
                && this.timedOutFoodContainerPos.equals(pos);
    }

    private void markAmmoContainerTimedOut(BlockPos pos) {
        this.timedOutAmmoContainerPos = pos.immutable();
        this.timedOutAmmoContainerSkipTicks = TIMED_OUT_CONTAINER_SKIP_TICKS;
        if (pos.equals(this.cachedAmmoContainerPos)) {
            this.cachedAmmoContainerPos = null;
        }
        this.ammoSourcePos = null;
        this.ammoSourceTravelTicks = 0;
        this.ammoSearchCooldown = 0;
    }

    private void markFoodContainerTimedOut(BlockPos pos) {
        this.timedOutFoodContainerPos = pos.immutable();
        this.timedOutFoodContainerSkipTicks = TIMED_OUT_CONTAINER_SKIP_TICKS;
        if (pos.equals(this.cachedFoodContainerPos)) {
            this.cachedFoodContainerPos = null;
        }
        this.foodSourcePos = null;
        this.foodSourceTravelTicks = 0;
        this.foodSearchCooldown = 0;
    }

    private void tickTimedOutContainerSkips() {
        if (this.timedOutAmmoContainerSkipTicks > 0 && --this.timedOutAmmoContainerSkipTicks == 0) {
            this.timedOutAmmoContainerPos = null;
        }

        if (this.timedOutFoodContainerSkipTicks > 0 && --this.timedOutFoodContainerSkipTicks == 0) {
            this.timedOutFoodContainerPos = null;
        }
    }

    private boolean isSearchableBlockEntity(BlockEntity blockEntity) {
        if (blockEntity == null) {
            return false;
        }

        ResourceLocation blockId = BuiltInRegistries.BLOCK.getKey(blockEntity.getBlockState().getBlock());
        if (TACZ_AMMO_STORAGE_BLOCK_IDS.contains(blockId)) {
            return true;
        }

        ResourceLocation id = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(blockEntity.getType());
        if (id == null) {
            return false;
        }

        if ("minecraft".equals(id.getNamespace())) {
            return true;
        }

        if ("sophisticatedstorage".equals(id.getNamespace())) {
            return true;
        }

        return this.isWhitelistedBlockEntityId(id);
    }

    private boolean isWhitelistedBlockEntityId(ResourceLocation blockEntityId) {
        for (String entry : Config.WHITELISTED_BLOCK_ENTITY_IDS.get()) {
            ResourceLocation whitelistedId;
            try {
                whitelistedId = ResourceLocation.parse(entry);
            } catch (Exception ignored) {
                continue;
            }

            if (blockEntityId.equals(whitelistedId)) {
                return true;
            }
        }

        return false;
    }

    private boolean isSearchableStorageBlockEntity(BlockEntity blockEntity, BlockPos pos) {
        return this.isSearchableBlockEntity(blockEntity)
                && (blockEntity instanceof Container || this.getItemHandler(blockEntity, pos) != null);
    }

    private IItemHandler getItemHandler(BlockEntity blockEntity, BlockPos pos) {
        if (blockEntity == null) {
            return null;
        }

        IItemHandler itemHandler = this.guard.level().getCapability(
                Capabilities.ItemHandler.BLOCK,
                pos,
                this.guard.level().getBlockState(pos),
                blockEntity,
                (Direction)null);
        if (itemHandler != null) {
            return itemHandler;
        }

        return this.getSophisticatedStorageItemHandler(blockEntity);
    }

    private IItemHandler getSophisticatedStorageItemHandler(BlockEntity blockEntity) {
        try {
            Method method = blockEntity.getClass().getMethod("getExternalItemHandler", Direction.class);
            Object itemHandler = method.invoke(blockEntity, new Object[] { null });
            return itemHandler instanceof IItemHandler handler ? handler : null;
        } catch (ReflectiveOperationException | SecurityException ignored) {
            return null;
        }
    }

    private boolean blockEntityHasCompatibleAmmo(BlockEntity blockEntity, BlockPos pos, ItemStack gunStack) {
        if (!this.isSearchableStorageBlockEntity(blockEntity, pos)) {
            return false;
        }

        if (blockEntity instanceof Container container && this.containerHasCompatibleAmmo(container, gunStack)) {
            return true;
        }

        IItemHandler itemHandler = this.getItemHandler(blockEntity, pos);
        return itemHandler != null && this.itemHandlerHasCompatibleAmmo(itemHandler, gunStack);
    }

    private boolean containerHasCompatibleAmmo(Container container, ItemStack gunStack) {
        for (int slot = 0; slot < container.getContainerSize(); ++slot) {
            ItemStack stack = container.getItem(slot);
            if (stack.isEmpty()) {
                continue;
            }

            IAmmo ammo = IAmmo.getIAmmoOrNull(stack);
            if (ammo != null && ammo.isAmmoOfGun(gunStack, stack)) {
                return true;
            }

            IAmmoBox ammoBox = stack.getItem() instanceof IAmmoBox box ? box : null;
            if (ammoBox != null && ammoBox.isAmmoBoxOfGun(gunStack, stack)
                    && (ammoBox.isCreative(stack) || ammoBox.isAllTypeCreative(stack) || ammoBox.getAmmoCount(stack) > 0)) {
                return true;
            }
        }

        return false;
    }

    private boolean hasIncompatibleOffhandAmmo(ItemStack gunStack) {
        ItemStack offhandStack = this.guard.guardInventory.getItem(GUARD_OFFHAND_INVENTORY_SLOT);
        IAmmoBox ammoBox = offhandStack.getItem() instanceof IAmmoBox box ? box : null;
        if (ammoBox != null && !ammoBox.isCreative(offhandStack) && !ammoBox.isAllTypeCreative(offhandStack)
                && (ammoBox.getAmmoCount(offhandStack) <= 0
                || ammoBox.getAmmoId(offhandStack).equals(DefaultAssets.EMPTY_AMMO_ID))) {
            // Keep an empty finite ammo box in the offhand so an infinite source can refill it.
            return false;
        }

        return !offhandStack.isEmpty()
                && this.isAmmoItem(offhandStack)
                && !this.isCompatibleAmmoStack(gunStack, offhandStack);
    }

    private void clearIncompatibleOffhandAmmo(ItemStack gunStack) {
        ItemStack offhandStack = this.guard.guardInventory.getItem(GUARD_OFFHAND_INVENTORY_SLOT);
        if (!this.hasIncompatibleOffhandAmmo(gunStack)) {
            return;
        }

        ItemStack stackToStore = offhandStack.copy();
        this.guard.guardInventory.setItem(GUARD_OFFHAND_INVENTORY_SLOT, ItemStack.EMPTY);
        this.guard.guardInventory.setChanged();

        ItemStack leftover = this.storeStackInNearbyContainer(stackToStore);
        if (!leftover.isEmpty()) {
            this.dropStack(leftover);
        }

        this.ammoSourcePos = null;
        this.cachedAmmoContainerPos = null;
        this.ammoSourceTravelTicks = 0;
        this.ammoSearchCooldown = 0;
    }

    private boolean isAmmoItem(ItemStack stack) {
        return IAmmo.getIAmmoOrNull(stack) != null || stack.getItem() instanceof IAmmoBox;
    }

    private boolean isCompatibleAmmoStack(ItemStack gunStack, ItemStack ammoStack) {
        IAmmo ammo = IAmmo.getIAmmoOrNull(ammoStack);
        if (ammo != null) {
            return ammo.isAmmoOfGun(gunStack, ammoStack);
        }

        IAmmoBox ammoBox = ammoStack.getItem() instanceof IAmmoBox box ? box : null;
        return ammoBox != null && ammoBox.isAmmoBoxOfGun(gunStack, ammoStack)
                && (ammoBox.isCreative(ammoStack) || ammoBox.isAllTypeCreative(ammoStack) || ammoBox.getAmmoCount(ammoStack) > 0);
    }

    private ItemStack storeStackInNearbyContainer(ItemStack stack) {
        ItemStack remaining = stack.copy();
        BlockPos guardPos = this.guard.blockPosition();
        int ammoSearchRadius = Config.AMMO_SEARCH_RADIUS.get();

        while (!remaining.isEmpty()) {
            BlockPos nearest = null;
            double nearestDistance = Double.MAX_VALUE;

            for (BlockPos pos : BlockPos.withinManhattan(guardPos, ammoSearchRadius, ammoSearchRadius, ammoSearchRadius)) {
                if (pos.distSqr(guardPos) > ammoSearchRadius * ammoSearchRadius) {
                    continue;
                }

                BlockEntity blockEntity = this.guard.level().getBlockEntity(pos);
                if (!this.blockEntityCanAccept(blockEntity, pos, remaining)) {
                    continue;
                }

                double distance = pos.distSqr(guardPos);
                if (distance < nearestDistance) {
                    nearestDistance = distance;
                    nearest = pos.immutable();
                }
            }

            if (nearest == null) {
                return remaining;
            }

            BlockEntity blockEntity = this.guard.level().getBlockEntity(nearest);
            if (!this.isSearchableStorageBlockEntity(blockEntity, nearest)) {
                return remaining;
            }

            int previousCount = remaining.getCount();
            remaining = this.insertStackIntoBlockEntity(blockEntity, nearest, remaining);
            blockEntity.setChanged();
            if (remaining.getCount() >= previousCount) {
                return remaining;
            }
        }

        return remaining;
    }

    private boolean blockEntityCanAccept(BlockEntity blockEntity, BlockPos pos, ItemStack stack) {
        if (!this.isSearchableStorageBlockEntity(blockEntity, pos)) {
            return false;
        }

        if (blockEntity instanceof Container container && this.containerCanAccept(container, stack)) {
            return true;
        }

        IItemHandler itemHandler = this.getItemHandler(blockEntity, pos);
        return itemHandler != null && this.itemHandlerCanAccept(itemHandler, stack);
    }

    private boolean containerCanAccept(Container container, ItemStack stack) {
        for (int slot = 0; slot < container.getContainerSize(); ++slot) {
            ItemStack existing = container.getItem(slot);
            if (existing.isEmpty()) {
                return true;
            }

            if (ItemStack.isSameItemSameComponents(existing, stack) && existing.getCount() < existing.getMaxStackSize()) {
                return true;
            }
        }

        return false;
    }

    private boolean itemHandlerHasCompatibleAmmo(IItemHandler itemHandler, ItemStack gunStack) {
        for (int slot = 0; slot < itemHandler.getSlots(); ++slot) {
            ItemStack stack = itemHandler.getStackInSlot(slot);
            if (stack.isEmpty()) {
                continue;
            }

            IAmmo ammo = IAmmo.getIAmmoOrNull(stack);
            if (ammo != null && ammo.isAmmoOfGun(gunStack, stack)) {
                return true;
            }

            IAmmoBox ammoBox = stack.getItem() instanceof IAmmoBox box ? box : null;
            if (ammoBox != null && ammoBox.isAmmoBoxOfGun(gunStack, stack)
                    && (ammoBox.isCreative(stack) || ammoBox.isAllTypeCreative(stack) || ammoBox.getAmmoCount(stack) > 0)) {
                return true;
            }
        }

        return false;
    }

    private boolean itemHandlerCanAccept(IItemHandler itemHandler, ItemStack stack) {
        ItemStack remaining = stack.copy();
        for (int slot = 0; slot < itemHandler.getSlots() && !remaining.isEmpty(); ++slot) {
            remaining = itemHandler.insertItem(slot, remaining, true);
        }

        return remaining.getCount() < stack.getCount();
    }

    private ItemStack insertStackIntoBlockEntity(BlockEntity blockEntity, BlockPos pos, ItemStack stack) {
        if (blockEntity instanceof Container container) {
            return this.insertStackIntoContainer(container, stack);
        }

        IItemHandler itemHandler = this.getItemHandler(blockEntity, pos);
        return itemHandler != null ? this.insertStackIntoItemHandler(itemHandler, stack) : stack;
    }

    private ItemStack insertStackIntoContainer(Container container, ItemStack stack) {
        ItemStack remaining = stack.copy();

        for (int slot = 0; slot < container.getContainerSize() && !remaining.isEmpty(); ++slot) {
            ItemStack existing = container.getItem(slot);
            if (existing.isEmpty() || !ItemStack.isSameItemSameComponents(existing, remaining)) {
                continue;
            }

            int move = Math.min(remaining.getCount(), existing.getMaxStackSize() - existing.getCount());
            if (move > 0) {
                existing.grow(move);
                remaining.shrink(move);
            }
        }

        for (int slot = 0; slot < container.getContainerSize() && !remaining.isEmpty(); ++slot) {
            if (!container.getItem(slot).isEmpty()) {
                continue;
            }

            int move = Math.min(remaining.getCount(), remaining.getMaxStackSize());
            container.setItem(slot, remaining.split(move));
        }

        return remaining;
    }

    private ItemStack insertStackIntoItemHandler(IItemHandler itemHandler, ItemStack stack) {
        ItemStack remaining = stack.copy();
        for (int slot = 0; slot < itemHandler.getSlots() && !remaining.isEmpty(); ++slot) {
            remaining = itemHandler.insertItem(slot, remaining, false);
        }

        return remaining;
    }

    private void dropStack(ItemStack stack) {
        if (stack.isEmpty()) {
            return;
        }

        this.guard.level().addFreshEntity(new ItemEntity(
                this.guard.level(),
                this.guard.getX(),
                this.guard.getY(),
                this.guard.getZ(),
                stack));
    }

    private void tickAmmoResupply(ItemStack gunStack) {
        BlockEntity blockEntity = this.guard.level().getBlockEntity(this.ammoSourcePos);
        if (!this.blockEntityHasCompatibleAmmo(blockEntity, this.ammoSourcePos, gunStack)) {
            if (this.ammoSourcePos.equals(this.cachedAmmoContainerPos)) {
                this.cachedAmmoContainerPos = null;
            }
            this.ammoSourcePos = null;
            this.ammoSourceTravelTicks = 0;
            return;
        }

        if (this.guard.distanceToSqr(this.ammoSourcePos.getX() + 0.5D, this.ammoSourcePos.getY() + 0.5D, this.ammoSourcePos.getZ() + 0.5D) > AMMO_CONTAINER_REACH_SQR) {
            if (++this.ammoSourceTravelTicks >= Config.CONTAINER_REACH_TIMEOUT_TICKS.get()) {
                this.markAmmoContainerTimedOut(this.ammoSourcePos);
                this.tryStartAmmoResupply(gunStack);
                return;
            }

            this.guard.getNavigation().moveTo(this.ammoSourcePos.getX() + 0.5D, this.ammoSourcePos.getY(), this.ammoSourcePos.getZ() + 0.5D, 0.8D);
            return;
        }

        this.ammoSourceTravelTicks = 0;
        this.guard.getNavigation().stop();
        this.extractMaxCompatibleAmmo(blockEntity, this.ammoSourcePos, gunStack);
        if (this.blockEntityHasCompatibleAmmo(blockEntity, this.ammoSourcePos, gunStack)) {
            this.cachedAmmoContainerPos = this.ammoSourcePos;
        } else if (this.ammoSourcePos.equals(this.cachedAmmoContainerPos)) {
            this.cachedAmmoContainerPos = null;
        }
        this.ammoSourcePos = null;
    }

    private void extractMaxCompatibleAmmo(BlockEntity blockEntity, BlockPos pos, ItemStack gunStack) {
        if (blockEntity instanceof Container container) {
            this.extractMaxCompatibleAmmo(container, gunStack);
            return;
        }

        IItemHandler itemHandler = this.getItemHandler(blockEntity, pos);
        if (itemHandler != null) {
            this.extractMaxCompatibleAmmo(blockEntity, itemHandler, gunStack);
        }
    }

    private void extractMaxCompatibleAmmo(Container container, ItemStack gunStack) {
        int looseAmmoCount = this.countLooseCompatibleAmmo(container, gunStack);
        int looseAmmoToTake = looseAmmoCount;
        if (looseAmmoToTake > 0) {
            this.extractLooseCompatibleAmmo(container, gunStack, looseAmmoToTake);
        }

        this.extractMaxAmmoBoxRounds(container, gunStack);
        container.setChanged();
    }

    private void extractMaxCompatibleAmmo(BlockEntity blockEntity, IItemHandler itemHandler, ItemStack gunStack) {
        int looseAmmoCount = this.countLooseCompatibleAmmo(itemHandler, gunStack);
        if (looseAmmoCount > 0) {
            this.extractLooseCompatibleAmmo(itemHandler, gunStack, looseAmmoCount);
        }

        this.extractMaxAmmoBoxRounds(blockEntity, itemHandler, gunStack);
        blockEntity.setChanged();
    }

    private int countLooseCompatibleAmmo(Container container, ItemStack gunStack) {
        int count = 0;
        for (int slot = 0; slot < container.getContainerSize(); ++slot) {
            ItemStack stack = container.getItem(slot);
            IAmmo ammo = IAmmo.getIAmmoOrNull(stack);
            if (ammo != null && ammo.isAmmoOfGun(gunStack, stack)) {
                count += stack.getCount();
            }
        }
        return count;
    }

    private int countLooseCompatibleAmmo(IItemHandler itemHandler, ItemStack gunStack) {
        int count = 0;
        for (int slot = 0; slot < itemHandler.getSlots(); ++slot) {
            ItemStack stack = itemHandler.getStackInSlot(slot);
            IAmmo ammo = IAmmo.getIAmmoOrNull(stack);
            if (ammo != null && ammo.isAmmoOfGun(gunStack, stack)) {
                count += stack.getCount();
            }
        }
        return count;
    }

    private void extractLooseCompatibleAmmo(Container container, ItemStack gunStack, int amountToTake) {
        int remaining = amountToTake;
        for (int slot = 0; slot < container.getContainerSize() && remaining > 0; ++slot) {
            ItemStack stack = container.getItem(slot);
            IAmmo ammo = IAmmo.getIAmmoOrNull(stack);
            if (ammo == null || !ammo.isAmmoOfGun(gunStack, stack)) {
                continue;
            }

            int count = Math.min(remaining, stack.getCount());
            ItemStack extracted = container.removeItem(slot, count);
            ItemStack leftover = this.insertIntoGuardInventory(extracted);
            if (!leftover.isEmpty()) {
                this.returnToContainer(container, slot, leftover);
                remaining = 0;
            } else {
                remaining -= count;
            }
        }
    }

    private void extractLooseCompatibleAmmo(IItemHandler itemHandler, ItemStack gunStack, int amountToTake) {
        int remaining = amountToTake;
        for (int slot = 0; slot < itemHandler.getSlots() && remaining > 0; ++slot) {
            ItemStack stack = itemHandler.getStackInSlot(slot);
            IAmmo ammo = IAmmo.getIAmmoOrNull(stack);
            if (ammo == null || !ammo.isAmmoOfGun(gunStack, stack)) {
                continue;
            }

            int count = Math.min(remaining, stack.getCount());
            ItemStack extracted = itemHandler.extractItem(slot, count, false);
            if (extracted.isEmpty()) {
                continue;
            }

            ItemStack leftover = this.insertIntoGuardInventory(extracted);
            if (!leftover.isEmpty()) {
                leftover = this.returnToItemHandler(itemHandler, slot, leftover);
                if (!leftover.isEmpty()) {
                    this.dropStack(leftover);
                }
                remaining = 0;
            } else {
                remaining -= extracted.getCount();
            }
        }
    }

    private void extractMaxAmmoBoxRounds(Container container, ItemStack gunStack) {
        for (int slot = 0; slot < container.getContainerSize(); ++slot) {
            ItemStack stack = container.getItem(slot);
            IAmmoBox ammoBox = stack.getItem() instanceof IAmmoBox box ? box : null;
            if (ammoBox == null || !ammoBox.isAmmoBoxOfGun(gunStack, stack)) {
                continue;
            }

            if (ammoBox.isCreative(stack) || ammoBox.isAllTypeCreative(stack)) {
                this.supplyCreativeAmmo(gunStack);
                continue;
            }

            int amountToTake = ammoBox.getAmmoCount(stack);
            if (amountToTake <= 0) {
                continue;
            }

            ItemStack extractedAmmo = AmmoItemBuilder.create()
                    .setId(ammoBox.getAmmoId(stack))
                    .setCount(amountToTake)
                    .build();
            ItemStack leftover = this.insertIntoGuardInventory(extractedAmmo);
            int inserted = amountToTake - leftover.getCount();
            if (inserted > 0) {
                int remainingAmmo = ammoBox.getAmmoCount(stack) - inserted;
                ammoBox.setAmmoCount(stack, remainingAmmo);
                if (remainingAmmo <= 0) {
                    ammoBox.setAmmoId(stack, DefaultAssets.EMPTY_AMMO_ID);
                }
            }
        }
    }

    private void extractMaxAmmoBoxRounds(BlockEntity blockEntity, IItemHandler itemHandler, ItemStack gunStack) {
        for (int slot = 0; slot < itemHandler.getSlots(); ++slot) {
            ItemStack stack = itemHandler.getStackInSlot(slot);
            IAmmoBox ammoBox = stack.getItem() instanceof IAmmoBox box ? box : null;
            if (ammoBox == null || !ammoBox.isAmmoBoxOfGun(gunStack, stack)) {
                continue;
            }

            if (ammoBox.isCreative(stack) || ammoBox.isAllTypeCreative(stack)) {
                this.supplyCreativeAmmo(gunStack);
                continue;
            }

            int amountToTake = ammoBox.getAmmoCount(stack);
            if (amountToTake <= 0) {
                continue;
            }

            ItemStack extractedBox = itemHandler.extractItem(slot, 1, false);
            IAmmoBox extractedAmmoBox = extractedBox.getItem() instanceof IAmmoBox box ? box : null;
            if (extractedAmmoBox == null) {
                continue;
            }

            ItemStack extractedAmmo = AmmoItemBuilder.create()
                    .setId(extractedAmmoBox.getAmmoId(extractedBox))
                    .setCount(extractedAmmoBox.getAmmoCount(extractedBox))
                    .build();
            ItemStack leftover = this.insertIntoGuardInventory(extractedAmmo);
            int inserted = extractedAmmo.getCount() - leftover.getCount();

            if (inserted > 0) {
                int remainingAmmo = extractedAmmoBox.getAmmoCount(extractedBox) - inserted;
                extractedAmmoBox.setAmmoCount(extractedBox, remainingAmmo);
                if (remainingAmmo <= 0) {
                    extractedAmmoBox.setAmmoId(extractedBox, DefaultAssets.EMPTY_AMMO_ID);
                }
            }

            ItemStack boxLeftover = this.returnToItemHandler(itemHandler, slot, extractedBox);
            if (!boxLeftover.isEmpty()) {
                this.dropStack(boxLeftover);
            }
            blockEntity.setChanged();
        }
    }

    private void supplyCreativeAmmo(ItemStack gunStack) {
        ResourceLocation ammoId = this.getAmmoIdForGun(gunStack);
        if (ammoId == null) {
            return;
        }

        ItemStack ammoStack = AmmoItemBuilder.create().setId(ammoId).build();
        if (ammoStack.isEmpty()) {
            return;
        }

        ItemStack offhandStack = this.guard.guardInventory.getItem(GUARD_OFFHAND_INVENTORY_SLOT);
        IAmmoBox offhandAmmoBox = offhandStack.getItem() instanceof IAmmoBox box ? box : null;
        if (offhandAmmoBox != null && !offhandAmmoBox.isCreative(offhandStack)
                && !offhandAmmoBox.isAllTypeCreative(offhandStack)) {
            ResourceLocation boxAmmoId = offhandAmmoBox.getAmmoId(offhandStack);
            if (boxAmmoId.equals(DefaultAssets.EMPTY_AMMO_ID) || boxAmmoId.equals(ammoId)) {
                long levelMultiplier = (long)Math.max(0, offhandAmmoBox.getAmmoLevel(offhandStack)) + 1L;
                long capacity = (long)ammoStack.getMaxStackSize()
                        * SyncConfig.AMMO_BOX_STACK_SIZE.get()
                        * levelMultiplier;
                int filledCount = (int)Math.min(Integer.MAX_VALUE, capacity);
                offhandAmmoBox.setAmmoId(offhandStack, ammoId);
                offhandAmmoBox.setAmmoCount(offhandStack, filledCount);
                this.guard.guardInventory.setChanged();
                return;
            }
        }

        ammoStack.setCount(ammoStack.getMaxStackSize());
        this.insertIntoGuardInventory(ammoStack);
    }

    private ResourceLocation getAmmoIdForGun(ItemStack gunStack) {
        IGun gun = IGun.getIGunOrNull(gunStack);
        if (gun == null) {
            return null;
        }

        ResourceLocation gunId = gun.getGunId(gunStack);
        CommonGunIndex gunIndex = gunId != null ? CommonAssetsManager.get().getGunIndex(gunId) : null;
        return gunIndex != null && gunIndex.getGunData() != null ? gunIndex.getGunData().getAmmoId() : null;
    }

    private ItemStack insertIntoGuardInventory(ItemStack stack) {
        ItemStack remaining = stack.copy();
        return this.insertIntoGuardInventorySlot(GUARD_OFFHAND_INVENTORY_SLOT, remaining);
    }

    private ItemStack insertIntoGuardInventorySlot(int slot, ItemStack stack) {
        if (stack.isEmpty()) {
            return stack;
        }

        ItemStack existing = this.guard.guardInventory.getItem(slot);
        if (!existing.isEmpty() && ItemStack.isSameItemSameComponents(existing, stack)) {
            int move = Math.min(stack.getCount(), existing.getMaxStackSize() - existing.getCount());
            if (move > 0) {
                existing.grow(move);
                stack.shrink(move);
                this.guard.guardInventory.setChanged();
            }
            return stack;
        }

        if (existing.isEmpty()) {
            int move = Math.min(stack.getCount(), stack.getMaxStackSize());
            this.guard.guardInventory.setItem(slot, stack.split(move));
            this.guard.guardInventory.setChanged();
        }

        return stack;
    }

    private void returnToContainer(Container container, int preferredSlot, ItemStack stack) {
        if (stack.isEmpty()) {
            return;
        }

        ItemStack existing = container.getItem(preferredSlot);
        if (existing.isEmpty()) {
            container.setItem(preferredSlot, stack);
            return;
        }

        if (ItemStack.isSameItemSameComponents(existing, stack)) {
            int move = Math.min(stack.getCount(), existing.getMaxStackSize() - existing.getCount());
            existing.grow(move);
            stack.shrink(move);
        }

        for (int slot = 0; slot < container.getContainerSize() && !stack.isEmpty(); ++slot) {
            if (container.getItem(slot).isEmpty()) {
                container.setItem(slot, stack);
                return;
            }
        }
    }

    private ItemStack returnToItemHandler(IItemHandler itemHandler, int preferredSlot, ItemStack stack) {
        if (stack.isEmpty()) {
            return stack;
        }

        ItemStack remaining = itemHandler.insertItem(preferredSlot, stack, false);
        for (int slot = 0; slot < itemHandler.getSlots() && !remaining.isEmpty(); ++slot) {
            if (slot == preferredSlot) {
                continue;
            }

            remaining = itemHandler.insertItem(slot, remaining, false);
        }

        return remaining;
    }

    private boolean hasPassiveEntityInLineOfFire(LivingEntity target) {
        Vec3 start = this.guard.getEyePosition();
        Vec3 end = target.getEyePosition();
        Vec3 shot = end.subtract(start);
        double shotLengthSqr = shot.lengthSqr();
        if (shotLengthSqr < 1.0E-4D) {
            return false;
        }

        double friendlyFireWidth = this.friendlyFireWidth();
        AABB searchBox = new AABB(start, end).inflate(friendlyFireWidth);
        for (LivingEntity entity : this.guard.level().getEntitiesOfClass(LivingEntity.class, searchBox)) {
            if (entity == this.guard || entity == target || !entity.isAlive() || entity instanceof Enemy) {
                continue;
            }

            Vec3 entityCenter = entity.getBoundingBox().getCenter();
            double projection = entityCenter.subtract(start).dot(shot) / shotLengthSqr;
            if (projection <= 0.05D || projection >= 0.95D) {
                continue;
            }

            Vec3 closestPoint = start.add(shot.scale(projection));
            double allowedWidth = friendlyFireWidth + entity.getBbWidth() * 0.5D;
            if (entityCenter.distanceToSqr(closestPoint) <= allowedWidth * allowedWidth) {
                return true;
            }
        }

        return false;
    }

    private void repositionShooterAroundLineOfFire(LivingEntity target) {
        BlockPos currentPos = this.guard.blockPosition();
        BlockPos bestPos = null;
        double bestScore = Double.MAX_VALUE;
        int skipped = 0;

        for (BlockPos candidate : BlockPos.withinManhattan(currentPos, FRIENDLY_FIRE_REPOSITION_RADIUS, 1, FRIENDLY_FIRE_REPOSITION_RADIUS)) {
            if (candidate.equals(currentPos) || candidate.distSqr(currentPos) > FRIENDLY_FIRE_REPOSITION_RADIUS * FRIENDLY_FIRE_REPOSITION_RADIUS) {
                continue;
            }

            if (skipped++ < this.repositionAttemptOffset) {
                continue;
            }

            double x = candidate.getX() + 0.5D;
            double y = candidate.getY();
            double z = candidate.getZ() + 0.5D;
            if (target.distanceToSqr(x, y, z) > this.defaultAttackRangeSqr()) {
                continue;
            }

            if (!this.positionHasClearLineOfFire(candidate, target)) {
                continue;
            }

            Path path = this.guard.getNavigation().createPath(candidate, 0);
            if (path == null || !path.canReach()) {
                continue;
            }

            double score = candidate.distSqr(currentPos) + target.distanceToSqr(x, y, z) * 0.01D;
            if (score < bestScore) {
                bestScore = score;
                bestPos = candidate.immutable();
            }
        }

        this.repositionAttemptOffset = (this.repositionAttemptOffset + 3) % 16;
        if (bestPos != null) {
            this.guard.getNavigation().moveTo(bestPos.getX() + 0.5D, bestPos.getY(), bestPos.getZ() + 0.5D, 0.9D);
        }
    }

    private void repositionShooterAroundBlockedView(LivingEntity target) {
        BlockPos currentPos = this.guard.blockPosition();
        for (int attempt = 0; attempt < BLOCKED_VIEW_REPOSITION_ATTEMPTS; ++attempt) {
            int dx = this.guard.getRandom().nextInt(BLOCKED_VIEW_REPOSITION_RADIUS * 2 + 1) - BLOCKED_VIEW_REPOSITION_RADIUS;
            int dy = this.guard.getRandom().nextInt(3) - 1;
            int dz = this.guard.getRandom().nextInt(BLOCKED_VIEW_REPOSITION_RADIUS * 2 + 1) - BLOCKED_VIEW_REPOSITION_RADIUS;
            BlockPos candidate = currentPos.offset(dx, dy, dz);

            if (candidate.equals(currentPos) || candidate.distSqr(currentPos) > BLOCKED_VIEW_REPOSITION_RADIUS * BLOCKED_VIEW_REPOSITION_RADIUS) {
                continue;
            }

            double x = candidate.getX() + 0.5D;
            double y = candidate.getY();
            double z = candidate.getZ() + 0.5D;
            if (target.distanceToSqr(x, y, z) > this.defaultAttackRangeSqr()) {
                continue;
            }

            if (!this.positionHasUnobstructedBlockView(candidate, target)) {
                continue;
            }

            Path path = this.guard.getNavigation().createPath(candidate, 0);
            if (path == null || !path.canReach()) {
                continue;
            }

            this.guard.getNavigation().moveTo(x, y, z, 0.9D);
            return;
        }
    }

    private boolean positionHasClearLineOfFire(BlockPos candidate, LivingEntity target) {
        Vec3 start = new Vec3(candidate.getX() + 0.5D, this.guard.getEyeY(), candidate.getZ() + 0.5D);
        Vec3 end = target.getEyePosition();
        Vec3 shot = end.subtract(start);
        double shotLengthSqr = shot.lengthSqr();
        if (shotLengthSqr < 1.0E-4D) {
            return false;
        }

        double friendlyFireWidth = this.friendlyFireWidth();
        AABB searchBox = new AABB(start, end).inflate(friendlyFireWidth);
        for (LivingEntity entity : this.guard.level().getEntitiesOfClass(LivingEntity.class, searchBox)) {
            if (entity == this.guard || entity == target || !entity.isAlive() || entity instanceof Enemy) {
                continue;
            }

            Vec3 entityCenter = entity.getBoundingBox().getCenter();
            double projection = entityCenter.subtract(start).dot(shot) / shotLengthSqr;
            if (projection <= 0.05D || projection >= 0.95D) {
                continue;
            }

            Vec3 closestPoint = start.add(shot.scale(projection));
            double allowedWidth = friendlyFireWidth + entity.getBbWidth() * 0.5D;
            if (entityCenter.distanceToSqr(closestPoint) <= allowedWidth * allowedWidth) {
                return false;
            }
        }

        return true;
    }

    private boolean isViewBlockedByBlocks(LivingEntity target) {
        return !this.hasUnobstructedBlockView(this.guard.getEyePosition(), target.getEyePosition());
    }

    private boolean positionHasUnobstructedBlockView(BlockPos candidate, LivingEntity target) {
        double eyeOffset = this.guard.getEyeY() - this.guard.getY();
        Vec3 start = new Vec3(candidate.getX() + 0.5D, candidate.getY() + eyeOffset, candidate.getZ() + 0.5D);
        return this.hasUnobstructedBlockView(start, target.getEyePosition());
    }

    private boolean hasUnobstructedBlockView(Vec3 start, Vec3 end) {
        HitResult result = this.guard.level().clip(new ClipContext(
                start,
                end,
                ClipContext.Block.COLLIDER,
                ClipContext.Fluid.NONE,
                this.guard));
        return result.getType() == HitResult.Type.MISS;
    }

    private void aimAt(LivingEntity target) {
        double dx = target.getX() - this.guard.getX();
        double dy = target.getEyeY() - this.guard.getEyeY();
        double dz = target.getZ() - this.guard.getZ();
        double horizontalDistance = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float)(Mth.atan2(dz, dx) * Mth.RAD_TO_DEG) - 90.0F;
        float pitch = (float)(-(Mth.atan2(dy, horizontalDistance) * Mth.RAD_TO_DEG));

        this.guard.setYRot(yaw);
        this.guard.setYHeadRot(yaw);
        this.guard.yBodyRot = yaw;
        this.guard.setXRot(pitch);
    }
}
