package cn.woshiikun_1145.mcmod.choco.cssf.data;

import java.util.ArrayList;
import java.util.List;

/**
 * 【作用】单场对局的历史战绩记录（近 10 场保存于玩家档案 config/cssf/data/players/<uuid>.json
 *         的 recentMatches 字段，随 Gson 持久化）：记录地图、模式、阵营、胜负、个人击杀/死亡、
 *         对局时长、比分与全场成员名单（含各自击杀），供客户端"战绩"标签页展示与查看详情。
 *         胜负结果不单独落盘：由客户端按 myTeam/winnerTeam 派生（0=平局）。
 * 【被谁使用】PlayerProfile（recentMatches 列表元素，由 PlayerDataManager#recordMatchHistory 构建）；
 *           NetworkHandler（战绩 JSON 下发序列化）；客户端 HistoryCache（Gson 反序列化）与
 *           HistoryTabPanel（渲染）。
 */
public class MatchHistoryEntry {

    /** 每位玩家档案最多保留的历史战绩条数 */
    public static final int MAX_HISTORY = 10;

    // 对局结束时间戳（毫秒，客户端换算相对时间展示）
    private long timestamp;
    // 地图 ID（与 MatchSession#mapName 同源）
    private String mapName;
    // 模式："competitive" 竞技 / "casual" 休闲
    private String mode;
    // 是否爆破模式（爆破展示回合比分，死亡竞赛展示击杀比分）
    private boolean bomb;
    // 本人所在队伍（1 红 / 2 蓝）
    private int myTeam;
    // 胜方队伍（1/2，0 = 平局）
    private int winnerTeam;
    // 本人本场击杀数（取自 MatchSession#playerKills，非累计档案）
    private int kills;
    // 本人本场死亡数
    private int deaths;
    // 对局时长（秒）
    private int durationSeconds;
    // 比分：爆破 = 回合比分（team1/team2），死亡竞赛 = 双方总击杀（红/蓝）
    private int score1;
    private int score2;
    // 全场成员名单（含本人；客户端按 myTeam 拆分为队友/对手展示）
    private List<Member> players = new ArrayList<>();

    // Gson 反序列化所需的无参构造
    public MatchHistoryEntry() {}

    // 全场单个成员（名字 + UUID + 队伍 + 本场击杀 + 头像绑定）
    public static class Member {
        // 成员名（对局时缓存名）
        private String name;
        // 成员 UUID
        private String uuid;
        // 所在队伍（1/2）
        private int team;
        // 本场击杀数
        private int kills;
        // 本场死亡数
        private int deaths;
        // 头像绑定（QQ/B站类型与账号 ID）：存储对局结束时的绑定快照，但服务端下发战绩时
        // 会按成员 UUID 以当前档案绑定覆盖——客户端实际展示的是玩家"现在"的头像；
        // 空串 = 未绑定/档案已删除（客户端不显示头像）
        private String avatarType;
        // 头像绑定账号 ID
        private String avatarId;

        // Gson 反序列化所需的无参构造
        public Member() {}

        public Member(String name, String uuid, int team, int kills, int deaths, String avatarType, String avatarId) {
            this.name = name;
            this.uuid = uuid;
            this.team = team;
            this.kills = kills;
            this.deaths = deaths;
            this.avatarType = avatarType;
            this.avatarId = avatarId;
        }

        public String getName() { return name == null ? "" : name; }
        public String getUuid() { return uuid == null ? "" : uuid; }
        public int getTeam() { return team; }
        public int getKills() { return kills; }
        public int getDeaths() { return deaths; }
        public String getAvatarType() { return avatarType == null ? "" : avatarType; }
        public String getAvatarId() { return avatarId == null ? "" : avatarId; }
    }

    public long getTimestamp() { return timestamp; }
    public String getMapName() { return mapName == null ? "" : mapName; }
    public String getMode() { return mode == null ? "" : mode; }
    public boolean isBomb() { return bomb; }
    public int getMyTeam() { return myTeam; }
    public int getWinnerTeam() { return winnerTeam; }
    public int getKills() { return kills; }
    public int getDeaths() { return deaths; }
    public int getDurationSeconds() { return durationSeconds; }
    public int getScore1() { return score1; }
    public int getScore2() { return score2; }

    /** 全场成员列表（Gson 未写入时兜底空列表，防调用方 NPE） */
    public List<Member> getPlayers() {
        return players == null ? List.of() : players;
    }

    public void setTimestamp(long timestamp) { this.timestamp = timestamp; }
    public void setMapName(String mapName) { this.mapName = mapName == null ? "" : mapName; }
    public void setMode(String mode) { this.mode = mode == null ? "" : mode; }
    public void setBomb(boolean bomb) { this.bomb = bomb; }
    public void setMyTeam(int myTeam) { this.myTeam = myTeam; }
    public void setWinnerTeam(int winnerTeam) { this.winnerTeam = winnerTeam; }
    public void setKills(int kills) { this.kills = kills; }
    public void setDeaths(int deaths) { this.deaths = deaths; }
    public void setDurationSeconds(int durationSeconds) { this.durationSeconds = durationSeconds; }
    public void setScore1(int score1) { this.score1 = score1; }
    public void setScore2(int score2) { this.score2 = score2; }
    public void setPlayers(List<Member> players) {
        this.players = players == null ? new ArrayList<>() : players;
    }
}
