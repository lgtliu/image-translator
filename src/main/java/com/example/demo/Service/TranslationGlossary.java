package com.example.demo.service;

/**
 * 固定搭配与玩法名称的译法保护表（第一批 环节二；方案 3.5 修订）。
 *
 * <p>P0-04 的根因有两个：一是「按识别行逐条直译」把固定搭配拆开
 * （White Elephant 被拆成「白色 / 大象」）；二是旧表的目标译文本身有错
 * ——「白象交换」「秘密圣诞老人」，模型严格照做，错译被稳定复现。
 * 本轮按方案表4 修订译法，并提供 {@link #suggestion} 供
 * {@code TranslationValidator} 做译文回检。</p>
 */
public final class TranslationGlossary {

    /**
     * 术语条目：{原文, 建议译文, 语境说明}。
     * 建议译文用于提示词约束与译文校验；说明仅供提示词补充语境。
     */
    private static final String[][] ENTRIES = {
            {"White Elephant", "白象礼物交换",
                    "派对换礼玩法，不要直译为「白色大象」或「白象交换」"},
            {"Secret Santa", "匿名互赠",
                    "匿名互赠礼物的玩法（Secret Santa），不要拆成「秘密／圣诞老人」，也不要为凑全称把英文塞进译文"},
            {"WORLD'S OKAYEST PERSON", "全世界最凑合的人",
                    "英文自嘲梗，口语化整体译，不要拆 PERSON，也不要译成书面语；拆成两行时第一行（WORLD'S）译「全世界最」、第二行（OKAYEST PERSON）译「凑合的人」，第二行禁止自带「最」"},
            {"World's Okayest", "全世界最凑合的人",
                    "幽默自嘲式称号，保留调侃语气"},
            {"OKAYEST PERSON", "凑合的人",
                    "与上一行 WORLD'S（全世界最）连读；不要自带「最」，避免与上一行重复"},
            {"This one makes them work for the joke", "这个得让人费点劲才笑得出来",
                    "营销文案，口语化；禁止直译成「让人为玩笑而工作」"},
            {"makes them work for the joke", "得费点劲才笑得出来",
                    "同上，禁止逐词直译"},
            {"Swap Laugh = Repeat!", "换礼、大笑、再来一次！",
                    "按标语处理，不逐词直译"},
            {"Swap Laugh", "换礼、大笑、再来一次！",
                    "标语片段，与 Repeat! 连读时整体处理"},
            {"Made For The Friend Group", "专为好友小圈子设计",
                    "去掉「定制」，强调好友圈属性"},
            {"One Laugh", "只笑一次",
                    "补足动量，不要直译为「一笑」"},
            {"Keep Opening", "继续拆",
                    "礼物场景中的开箱邀请"},
            {"Better Than Another Boring Gag Gift", null,
                    "标题句：译成口语化对比句即可，不要逐词直译成「比…更好」这种弱表达，也不要硬塞超长译文"},
            {"Another Boring Gag Gift", "又一个无聊的整蛊礼物",
                    "整蛊礼物语境"},
            {"Gag Gift", "整蛊礼物",
                    "整蛊礼物"},
            {"chaos makers", "混乱制造者",
                    "指爱闹腾的人"},
            {"Best friends, siblings, coworkers", "挚友、兄弟姐妹、同事",
                    "人群列举"},
            {"The reaction is the real gift", "反应才是真正的礼物",
                    "徽章标语；拆成两行时按行自然分段，连读成完整的一句"},
            {"Made For", "专为",
                    "与 The Friend Group 连读为「专为好友小圈子设计」，单独出现时只译本行片段"},
            {"The Friend Group", "好友小圈子",
                    "与 Made For 连读，见上条"},
            {"Full Unboxing Experience", "完整拆箱体验",
                    "营销文案，与 One Laugh 形成对比"},
            {"Perfect Gag Gift", "完美的整蛊礼物",
                    "营销文案"},
            {"The Reveal", "揭晓时刻",
                    "开箱揭晓环节的短标题"},
            {"Ready To", "准备就绪",
                    "与 Prank Again 连读为「准备就绪，再次恶作剧」，单独出现时只译本行片段"},
            {"Prank Again", "再次恶作剧",
                    "整蛊玩具语境"},
            {"Prank It.", "恶作剧一把。",
                    "祈使短标语"},
            {"Reset It. Pass It On.", "重置它，传递下去。",
                    "玩法说明，两个短句"},
            {"Reset In Seconds", "几秒钟内重置",
                    "玩法说明，与 Reset 图标连用"},
            {"No Effort", "毫不费劲",
                    "反讽对比标签，与 Predictable / Forgettable 同组"},
            {"Forgettable", "转眼就忘",
                    "反讽对比标签，形容无聊的普通礼物"},
            {"WORLD'S", "全世界最",
                    "标题第一行，与 OKAYEST PERSON 连读成「全世界最凑合的人」；仅当单独出现时使用"},
    };

    private TranslationGlossary() {
    }

    /**
     * 生成追加到 system prompt 的术语约束段。
     *
     * @return 英文提示词片段；无条目时返回空串
     */
    public static String promptSection() {
        if (ENTRIES.length == 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(" (7) Glossary — these are fixed expressions; translate them as a whole, ")
          .append("never word by word. ")
          .append("If one expression is split across consecutive items, translate each item's own fragment ")
          .append("naturally so that reading them in order gives the full phrase once — never repeat the ")
          .append("whole phrase in every item:\n");
        for (String[] entry : ENTRIES) {
            sb.append("   - \"").append(entry[0]).append("\" => ");
            if (entry[1] == null || entry[1].isBlank()) {
                sb.append("translate freely, no fixed rendering");
            } else {
                sb.append(entry[1]);
            }
            if (entry[2] != null && !entry[2].isBlank()) {
                sb.append(" (").append(entry[2]).append(')');
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    /**
     * 判断某条原文是否命中固定搭配。
     *
     * @param text 原文
     * @return 命中的条目原文，未命中返回 null
     */
    public static String match(String text) {
        int index = matchIndex(text);
        return index < 0 ? null : ENTRIES[index][0];
    }

    /**
     * 命中术语的建议译文（方案 3.5：译文必须包含建议词，否则判 glossary 告警）。
     *
     * @param matchedTerm {@link #match} 返回的条目原文
     * @return 建议译文；未命中返回 null
     */
    public static String suggestion(String matchedTerm) {
        if (matchedTerm == null) {
            return null;
        }
        for (String[] entry : ENTRIES) {
            if (entry[0].equalsIgnoreCase(matchedTerm)) {
                return entry[1];
            }
        }
        return null;
    }

    /** 内部：命中条目下标。OCR 常把词间空格吃掉（Thisonemakes...），比较时统一去空白。 */
    private static int matchIndex(String text) {
        if (text == null) {
            return -1;
        }
        String normalized = squeeze(text);
        for (int i = 0; i < ENTRIES.length; i++) {
            if (normalized.contains(squeeze(ENTRIES[i][0]))) {
                return i;
            }
        }
        return -1;
    }

    /** 归一化：小写、统一撇号、去掉所有空白与零宽字符。 */
    private static String squeeze(String s) {
        return s.replace('’', '\'').replace('\u200b', ' ')
                .replaceAll("\\s+", "").toLowerCase();
    }
}
