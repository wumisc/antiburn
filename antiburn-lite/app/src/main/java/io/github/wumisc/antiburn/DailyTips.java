package io.github.wumisc.antiburn;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZonedDateTime;

/**
 * v3.6.15：实况（超级岛 / 焦点通知）底部的每日温馨提示。
 *
 * <p>用户要求「每天不一样的一条，类似于游本昌老爷爷的话风」。
 * 这里全部是原创短句，走朴实、慢悠悠、劝人宽心的长辈口吻，不冒用老先生原话。
 * 每条控制在 8 个字以内 —— 超级岛摘要态只放得下 8 个字，短句才能整句显示、不被拦腰截断。</p>
 *
 * <p>轮换只用本地日期 epochDay 取模：同一天反复刷新文案固定，过零点自动换下一条，
 * 一轮 76 天内不重复。不联网、不读配置、不产生存储写入。</p>
 */
public final class DailyTips {

    /** 每日一条；按顺序轮换，全部 ≤8 字。 */
    static final String[] TIPS = {
            "慢慢来，不着急",
            "心宽，路就宽",
            "先喝口热水吧",
            "别急，歇一歇",
            "日子慢慢过",
            "平安就是福",
            "笑一笑，十年少",
            "难事总会过去",
            "天冷多穿点",
            "事缓则圆",
            "饭吃七分饱",
            "睡个好觉最要紧",
            "对自己好一点",
            "车到山前必有路",
            "留得青山在",
            "莫生气，气坏身",
            "心静自然凉",
            "慢慢走，稳稳走",
            "太阳明天照样升",
            "好好活着就是本钱",
            "日子是过给自己的",
            "今天也要好好吃饭",
            "心急吃不了热豆腐",
            "退一步海阔天空",
            "家和万事兴",
            "儿孙自有儿孙福",
            "先把眼前事做好",
            "多一事不如少一事",
            "不慌不忙",
            "日子长着呢",
            "慢慢熬，总会甜",
            "水到渠成",
            "船到桥头自然直",
            "少计较，多欢喜",
            "身体健康最值钱",
            "知足常乐",
            "吃得香，睡得着",
            "有人惦记就是福",
            "别忘了抬头看天",
            "一步一步来",
            "今天比昨天好",
            "凡事往好处想",
            "别把话说太满",
            "留点余地给明天",
            "和气生财",
            "再难也会过去的",
            "别怕，有我在",
            "天塌下来有高个",
            "活着就有盼头",
            "手心手背都是肉",
            "做人要厚道",
            "吃亏是福",
            "别跟自己过不去",
            "把心放宽",
            "小事别往心里去",
            "做完一件算一件",
            "一觉睡到大天亮",
            "明天又是新一天",
            "天冷记得添衣裳",
            "有人陪就不冷",
            "别省那口热乎饭",
            "日子要有点烟火气",
            "慢慢来，比较快",
            "心定了，事就顺了",
            "把身体照顾好",
            "一辈子还长着呢",
            "别急着下结论",
            "先把自己哄明白",
            "该吃吃，该睡睡",
            "想开点没啥大不了",
            "这点事不算啥",
            "明天太阳照常升起",
            "有口热饭就是福",
            "慢慢来，别摔着",
            "路上慢点走",
            "有啥事明天再说",
    };

    private DailyTips() {
    }

    /** 今天（本机时区）的一条。 */
    static String today() {
        return forEpochDay(LocalDate.now().toEpochDay());
    }

    /** 指定 epochDay 的一条；同日固定、次日必换。 */
    static String forEpochDay(long epochDay) {
        int idx = (int) Math.floorMod(epochDay, (long) TIPS.length);
        return TIPS[idx];
    }

    /**
     * 离下一个本地零点还有多少毫秒（至少 1 秒），供常驻通知在零点后及时换句。
     */
    static long millisUntilNextDay() {
        try {
            ZonedDateTime now = ZonedDateTime.now();
            ZonedDateTime next = now.toLocalDate().plusDays(1).atStartOfDay(now.getZone());
            long ms = Duration.between(now, next).toMillis();
            return Math.max(1000L, ms);
        } catch (Throwable ignored) {
            return 3600_000L;
        }
    }
}