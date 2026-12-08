import { definePlugin, type RichCandidate, type TranslationContext } from "@nexime/sdk";

/**
 * Classic Chinese misspelling variants -> normative form (Rime-ice / pro_comment_format parity).
 * Attaches a subtle `comment` reminder only when a candidate matches a known typo variant,
 * without ever adding `.nx-badge` pills or cluttering normative candidates.
 */
export const TYPO_CORRECTIONS: Readonly<Record<string, string>> = {
  曾今: "曾经",
  按步就班: "按部就班",
  迫不急待: "迫不及待",
  走头无路: "走投无路",
  默守成规: "墨守成规",
  再接再励: "再接再厉",
  穿流不息: "川流不息",
  甘败下风: "甘拜下风",
  世外桃园: "世外桃源",
  金榜提名: "金榜题名",
  按耐: "按捺",
  按耐不住: "按捺不住",
  魔蝎座: "摩羯座",
  血脉喷张: "血脉偾张",
  一愁莫展: "一筹莫展",
  一诺千斤: "一诺千金",
  不径而走: "不胫而走",
  不加思索: "不假思索",
  不可思义: "不可思议",
  出奇致胜: "出奇制胜",
  专心至志: "专心致志",
  滥芋充数: "滥竽充数",
  烩炙人口: "脍炙人口",
  既往不究: "既往不咎",
  变本加利: "变本加厉",
  名列前矛: "名列前茅",
  谈笑风声: "谈笑风生",
  欢渡春节: "欢度春节",
  渡假: "度假",
  渡假村: "度假村",
  针贬时弊: "针砭时弊",
  关怀倍至: "关怀备至",
  英雄倍出: "英雄辈出",
  人材辈出: "人才辈出",
  娇揉造作: "矫揉造作",
  相形见拙: "相形见绌",
  草管人命: "草菅人命",
  歪风斜气: "歪风邪气",
  直接了当: "直截了当",
  振耳欲聋: "震耳欲聋",
  震聋发聩: "振聋发聩",
  悬梁刺骨: "悬梁刺股",
  鼎立相助: "鼎力相助",
  随声附合: "随声附和",
  委屈求全: "委曲求全",
  民生凋蔽: "民生凋敝",
  明查秋毫: "明察秋毫",
  试目以待: "拭目以待",
  披星带月: "披星戴月",
  张慌失措: "张皇失措",
  仓惶失措: "仓皇失措",
  鬼鬼崇崇: "鬼鬼祟祟",
  祟拜: "崇拜",
  松驰: "松弛",
  一张一驰: "一张一弛",
  寒喧: "寒暄",
  渲泄: "宣泄",
  幅射: "辐射",
  震憾: "震撼",
  震憾人心: "震撼人心",
  遗撼: "遗憾",
  报歉: "抱歉",
  报消: "报销",
  烦燥: "烦躁",
  急燥: "急躁",
  枯躁: "枯燥",
  步署: "部署",
  脉膊: "脉搏",
  装璜: "装潢",
  峻工: "竣工",
  严竣: "严峻",
  家俱: "家具",
  具乐部: "俱乐部",
  美仑美奂: "美轮美奂",
  美伦美奂: "美轮美奂",
  水笼头: "水龙头",
  名信片: "明信片",
  坐右铭: "座右铭",
  发仞: "发轫",
};

/**
 * Classic mispronunciation reminders keyed by `spaceSeparatedPinyin|candidateText`.
 * Only fires when the user actually typed the mispronounced Pinyin!
 */
export const MISPRONUNCIATION_REMINDERS: Readonly<Record<string, string>> = {
  "hun dun|馄饨": "hún tun",
  "zhu jiao|主角": "zhǔ jué",
  "jiao se|角色": "jué sè",
  "jiao dou shi|角斗士": "jué dòu shì",
  "shui fu|说服": "shuō fú",
  "mo yang|模样": "mú yàng",
  "yi mo yi yang|一模一样": "yī mú yī yàng",
  "zhuang mo zuo yang|装模作样": "zhuāng mú zuò yàng",
  "mo ban|模板": "mú bǎn",
  "mo ju|模具": "mú jù",
  "gei yu|给予": "jǐ yǔ",
  "bin lang|槟榔": "bīng láng",
  "nong tang|弄堂": "lòng táng",
  "xin kuan ti pang|心宽体胖": "xīn kuān tǐ pán",
  "mai yuan|埋怨": "mán yuàn",
  "xu yu wei she|虚与委蛇": "xū yǔ wēi yí",
  "mu na|木讷": "mù nè",
  "cao zhi|草薙": "cǎo tì",
  "cao zhi jing|草薙京": "cǎo tì jīng",
  "jia ping ao|贾平凹": "jiǎ píng wā",
  "qiang jin|强劲": "qiáng jìng",
  "ka bo zi|卡脖子": "qiǎ bó zi",
  "cheng zhi|称职": "chèn zhí",
  "jie si di li|歇斯底里": "xiē sī dǐ lǐ",
  "fa xiao|发酵": "fā jiào",
  "yin hong|殷红": "yān hóng",
  "pan yang hu|鄱阳湖": "pó yáng hú",
  "bo jing|脖颈": "bó gěng",
  "jie zha|结扎": "jié zā",
  "hai shen wei|海参崴": "hǎi shēn wǎi",
  "ci ya|龇牙": "zī yá",
  "tou pi xue|头皮屑": "tóu pí xiè",
  "yin jiu zhi ke|饮鸩止渴": "饮鸩(zhèn)止渴",
  "shan qi deng|氙气灯": "氙(xiān)气灯",
  "yin gai|应该": "应(yīng)该",
  "nian tie|粘贴": "粘(zhān)贴",
  "you hui juan|优惠券": "优惠券(quàn)",
  "pu ru|哺乳": "bǔ rǔ",
  "nao zu zhong|脑卒中": "nǎo cù zhòng",
  "guo pu|果脯": "guǒ fǔ",
  "zhi re|炽热": "chì rè",
};

function extractSpacedSyllables(ctx: TranslationContext): string {
  const seg = ctx.segments[0];
  if (!seg) return "";
  if (seg.syllables && seg.syllables.length > 0) {
    return seg.syllables.join(" ").toLowerCase();
  }
  if (seg.expandedPinyin) {
    return seg.expandedPinyin.replace(/'+/g, " ").trim().toLowerCase();
  }
  return "";
}

export default definePlugin({
  id: "corrector",
  name: "错音错字正音提示 (Corrector)",
  version: "1.1.0",
  author: "Nexime Team",
  platforms: ["linux", "windows", "android"],
  description:
    "对标 Rime-ice / pro_comment_format.lua：自动识别常见错别字与易错读音并附加极简正字提示",
  settings: [
    {
      key: "enableTypoComment",
      label: "启用错别字规范提示",
      description: "在易错别字候选后显示 → 规范写法（如 曾今 → 曾经）",
      group: "正字与正音",
      type: "boolean",
      default: true,
    },
    {
      key: "enableMispronunciation",
      label: "启用易错读音注音提示",
      description: "输入易错读音时提示标准声调（如 jiaose → 角色 jué sè）",
      group: "正字与正音",
      type: "boolean",
      default: true,
    },
    {
      key: "enableTypoBadge",
      label: "显示内联正字徽章 (Inline Typo Badge)",
      description: "为错别字候选额外附加醒目『正字』徽章标签（默认关闭以保持候选条极简）",
      group: "正字与正音",
      type: "boolean",
      default: false,
    },
  ],
  filters: [
    {
      name: "rime_corrector_filter",
      priority: 50,
      filter(candidates: RichCandidate[], ctx: TranslationContext): RichCandidate[] {
        const seg = ctx.segments[0];
        if (!seg || (seg.tag !== "pinyin" && seg.tag !== "shuangpin")) {
          return candidates;
        }

        const enableTypoComment = ctx.pluginSettings?.enableTypoComment !== false;
        const enableMispronunciation = ctx.pluginSettings?.enableMispronunciation !== false;
        const enableTypoBadge = ctx.pluginSettings?.enableTypoBadge === true;
        if (!enableTypoComment && !enableMispronunciation) {
          return candidates;
        }

        const spacedPy = enableMispronunciation ? extractSpacedSyllables(ctx) : "";
        let mutated = false;
        const next = candidates.map((cand) => {
          if (cand.rich || cand.source === "raw_fallback") {
            return cand;
          }

          if (enableTypoComment) {
            const normative = TYPO_CORRECTIONS[cand.text];
            if (normative) {
              mutated = true;
              return {
                ...cand,
                comment: `→ ${normative}`,
                badges: enableTypoBadge
                  ? [...(cand.badges ?? []), { text: "正字", tone: "warn" as const }]
                  : cand.badges,
              };
            }
          }

          if (enableMispronunciation && spacedPy) {
            const pronHint = MISPRONUNCIATION_REMINDERS[`${spacedPy}|${cand.text}`];
            if (pronHint) {
              mutated = true;
              return {
                ...cand,
                comment: pronHint,
              };
            }
          }

          return cand;
        });

        return mutated ? next : candidates;
      },
    },
  ],
});
