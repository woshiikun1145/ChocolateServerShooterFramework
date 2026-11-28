package cn.woshiikun_1145.mcmod.choco.cssf.bomb;

import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.MovementType;
import net.minecraft.entity.data.DataTracker;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;

/**
 * 【作用】C4 掉落实体（cssf:item_c4）：C4 携带者死亡时在死亡位置生成，替代原版死亡掉落物——
 *         自定义实体不会被服务器清理规则命中原版 ItemEntity（minecraft:item）时误删，
 *         也不受回合开始清理遗留 C4 物品掉落物的影响，保证掉落可见可拾取。
 *         T 方玩家靠近（战斗阶段，含回合间歇）即拾取获得 cssf:c4 物品并实体消失；
 *         回合开始/对局结束统一清理本局实体（C4 每回合重新指派）。
 * 【被谁使用】BombRoundManager#onPlayerDeath（携带者死亡生成）、
 *           BombInteractionManager#tickDroppedC4（T 方靠近拾取）、
 *           BombRoundManager#startRound / onMatchEnd（清理）、客户端 C4DropEntityRenderer（渲染）。
 */
public class C4DropEntity extends Entity {

    /** 所属对局 id（MatchSession.sessionId，NBT 持久化；用于按局精确清理与拾取归属判定） */
    private String matchId = "";

    public C4DropEntity(EntityType<?> type, World world) {
        super(type, world);
    }

    public String getMatchId() { return matchId; }

    public void setMatchId(String matchId) { this.matchId = matchId == null ? "" : matchId; }

    /**
     * 每 tick 推进：服务端侧简单下落（死亡可能发生在空中/水里，落到地面为止），落定后静止。
     */
    @Override
    public void tick() {
        super.tick();
        if (getWorld().isClient) return;
        if (!isOnGround()) {
            setVelocity(getVelocity().subtract(0, 0.04, 0));
            move(MovementType.SELF, getVelocity());
        } else {
            setVelocity(Vec3d.ZERO);
        }
    }

    /** 不可被推动（玩家碰撞/活塞等），保持掉落位置稳定。 */
    @Override
    public boolean isPushable() {
        return false;
    }

    @Override
    public void pushAwayFrom(Entity entity) {
        // 不可推动：忽略一切碰撞推挤
    }

    @Override
    protected void initDataTracker(DataTracker.Builder builder) {
        // 无同步数据：客户端渲染固定使用 cssf:c4 物品模型
    }

    @Override
    protected void readCustomDataFromNbt(NbtCompound nbt) {
        this.matchId = nbt.getString("MatchId");
    }

    @Override
    protected void writeCustomDataToNbt(NbtCompound nbt) {
        nbt.putString("MatchId", this.matchId);
    }
}
