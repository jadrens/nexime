package dev.nexime.ime

import java.util.Locale

enum class EmojiCategory(val label: String, val icon: String) {
    RECENT("最近", "🕒"),
    SMILEYS("表情", "😀"),
    PEOPLE("人物", "👋"),
    ANIMALS("动物", "🐶"),
    FOOD("美食", "🍔"),
    TRAVEL("旅行", "✈️"),
    ACTIVITIES("活动", "⚽"),
    OBJECTS("物品", "💡"),
    SYMBOLS_FLAGS("符号", "❤️")
}

data class EmojiEntry(
    val emoji: String,
    val category: EmojiCategory,
    val keywords: String,
    val skinTones: List<String> = emptyList()
)

/**
 * Pure-JVM categorized Unicode Emoji catalog (~640+ curated emojis) with bilingual
 * Chinese + English keyword search and UTS #51 skin-tone modifier variants.
 */
object EmojiCatalog {

    private val SKIN_MODIFIERS = listOf("\uD83C\uDFFB", "\uD83C\uDFFC", "\uD83C\uDFFD", "\uD83C\uDFFE", "\uD83C\uDFFF")

    /**
     * Generates the 5 Fitzpatrick skin-tone variants (`🏻🏼🏽🏾🏿`) per Unicode UTS #51
     * (strips `\uFE0F` on the base emoji before inserting the modifier, and places modifier
     * before `\u200D` ZWJ when present).
     */
    fun buildSkinToneVariants(baseEmoji: String): List<String> {
        val zwjIdx = baseEmoji.indexOf('\u200D')
        return if (zwjIdx > 0) {
            val head = baseEmoji.substring(0, zwjIdx).trimEnd('\uFE0F')
            val tail = baseEmoji.substring(zwjIdx)
            SKIN_MODIFIERS.map { mod -> "$head$mod$tail" }
        } else {
            val cleanBase = baseEmoji.trimEnd('\uFE0F')
            SKIN_MODIFIERS.map { mod -> "$cleanBase$mod" }
        }
    }

    private fun e(
        emoji: String,
        cat: EmojiCategory,
        kw: String,
        skin: Boolean = false
    ): EmojiEntry {
        return EmojiEntry(
            emoji = emoji,
            category = cat,
            keywords = kw,
            skinTones = if (skin) buildSkinToneVariants(emoji) else emptyList()
        )
    }

    val allEntries: List<EmojiEntry> = buildList(700) {
        // ==================== 1. SMILEYS & EMOTION (~125) ====================
        add(e("😀", EmojiCategory.SMILEYS, "笑 开心 高兴 哈哈 微笑 grin smile happy laugh"))
        add(e("😃", EmojiCategory.SMILEYS, "笑 开心 高兴 哈哈 大笑 smiley happy joy"))
        add(e("😄", EmojiCategory.SMILEYS, "笑 开心 高兴 哈哈 笑眯眯 smile happy laugh joy"))
        add(e("😁", EmojiCategory.SMILEYS, "笑 露齿笑 嘻嘻 开心 grin beam happy"))
        add(e("😆", EmojiCategory.SMILEYS, "哈哈 大笑 爆笑 开心 laugh haha xd"))
        add(e("😅", EmojiCategory.SMILEYS, "汗 尴尬 苦笑 哈哈 sweat smile awkward nervous"))
        add(e("🤣", EmojiCategory.SMILEYS, "笑死 爆笑 哈哈 滚地大笑 rofl laugh lol hilarious"))
        add(e("😂", EmojiCategory.SMILEYS, "笑哭 哈哈 笑死 眼泪 joy laugh lol tears cry"))
        add(e("🙂", EmojiCategory.SMILEYS, "微笑 呵呵 笑 slight smile ok"))
        add(e("🙃", EmojiCategory.SMILEYS, "倒脸 微笑 呵呵 无语 upside down smile sarcastic"))
        add(e("🫠", EmojiCategory.SMILEYS, "融化 尴尬 社死 害羞 melting face embarrassed"))
        add(e("😉", EmojiCategory.SMILEYS, "眨眼 调皮 懂的 wink flirt playful"))
        add(e("😊", EmojiCategory.SMILEYS, "微笑 开心 高兴 害羞 暖心 blush smile happy warm"))
        add(e("😇", EmojiCategory.SMILEYS, "天使 乖巧 善良 angel innocent halo"))
        add(e("🥰", EmojiCategory.SMILEYS, "爱心 喜欢 幸福 恋爱 smiling hearts love adore"))
        add(e("😍", EmojiCategory.SMILEYS, "花痴 喜欢 爱 星星眼 heart eyes love crush"))
        add(e("🤩", EmojiCategory.SMILEYS, "星星眼 崇拜 厉害 惊艳 star struck amazed wow"))
        add(e("😘", EmojiCategory.SMILEYS, "飞吻 亲亲 么么哒 爱 kiss love blow kiss"))
        add(e("😗", EmojiCategory.SMILEYS, "亲亲 亲吻 kiss"))
        add(e("☺️", EmojiCategory.SMILEYS, "微笑 开心 温柔 relaxed smile blush"))
        add(e("😚", EmojiCategory.SMILEYS, "亲亲 害羞 么么哒 kiss closed eyes"))
        add(e("😙", EmojiCategory.SMILEYS, "亲亲 微笑 kiss smile"))
        add(e("🥲", EmojiCategory.SMILEYS, "笑中带泪 感动 苦笑 smiling tear proud bittersweet"))
        add(e("😋", EmojiCategory.SMILEYS, "好吃 馋 美味 吐舌 yum delicious tasty tongue"))
        add(e("😛", EmojiCategory.SMILEYS, "吐舌 调皮 tongue playful"))
        add(e("😜", EmojiCategory.SMILEYS, "眨眼吐舌 调皮 搞怪 wink tongue crazy"))
        add(e("🤪", EmojiCategory.SMILEYS, "滑稽 搞怪 疯癫 zany goofy crazy"))
        add(e("😝", EmojiCategory.SMILEYS, "吐舌 鬼脸 调皮 squinting tongue silly"))
        add(e("🤑", EmojiCategory.SMILEYS, "发财 钱 财迷 暴富 money face rich dollar"))
        add(e("🤗", EmojiCategory.SMILEYS, "抱抱 拥抱 温暖 hug warm embrace"))
        add(e("🤭", EmojiCategory.SMILEYS, "偷笑 捂嘴 害羞 giggle oops hand over mouth"))
        add(e("🫢", EmojiCategory.SMILEYS, "惊讶 捂嘴 吃惊 gasp shock"))
        add(e("🫣", EmojiCategory.SMILEYS, "偷看 害羞 捂眼 peek shy"))
        add(e("🤫", EmojiCategory.SMILEYS, "嘘 安静 保密 shush quiet secret"))
        add(e("🤔", EmojiCategory.SMILEYS, "思考 沉思 疑惑 想想 thinking hmm wonder"))
        add(e("🫡", EmojiCategory.SMILEYS, "敬礼 致敬 收到 salute respect yes sir"))
        add(e("🤐", EmojiCategory.SMILEYS, "闭嘴 保密 拉链嘴 zipper mouth silent secret"))
        add(e("🤨", EmojiCategory.SMILEYS, "挑眉 怀疑 疑惑 raised eyebrow skeptical doubt"))
        add(e("😐", EmojiCategory.SMILEYS, "面无表情 无语 淡定 neutral meh blank"))
        add(e("😑", EmojiCategory.SMILEYS, "无语 沉默 淡定 expressionless blank"))
        add(e("😶", EmojiCategory.SMILEYS, "沉默 无言 没嘴 no mouth speechless silent"))
        add(e("🫥", EmojiCategory.SMILEYS, "隐身 透明 社恐 dotted line face invisible"))
        add(e("😏", EmojiCategory.SMILEYS, "坏笑 得意 奸笑 smirk smug sly"))
        add(e("😒", EmojiCategory.SMILEYS, "白眼 无语 鄙视 不屑 unamused annoyed side eye"))
        add(e("🙄", EmojiCategory.SMILEYS, "翻白眼 无语 嫌弃 eye roll whatever"))
        add(e("😬", EmojiCategory.SMILEYS, "尴尬 龇牙 紧张 grimace awkward cringe"))
        add(e("😮‍💨", EmojiCategory.SMILEYS, "叹气 松口气 呼气 exhale sigh relief"))
        add(e("🤥", EmojiCategory.SMILEYS, "撒谎 骗人 长鼻子 lying pinocchio liar"))
        add(e("😌", EmojiCategory.SMILEYS, "放心 安心 释然 满足 relieved calm peaceful"))
        add(e("😔", EmojiCategory.SMILEYS, "难过 失落 沮丧 pensive sad disappointed"))
        add(e("😪", EmojiCategory.SMILEYS, "困 睡觉 打瞌睡 sleepy tired"))
        add(e("🤤", EmojiCategory.SMILEYS, "流口水 馋 好吃 drool hungry yummy"))
        add(e("😴", EmojiCategory.SMILEYS, "睡觉 晚安 睡着 困 sleeping sleep zzz goodnight"))
        add(e("😷", EmojiCategory.SMILEYS, "口罩 生病 感冒 mask sick covid"))
        add(e("🤒", EmojiCategory.SMILEYS, "发烧 生病 体温计 fever sick thermometer"))
        add(e("🤕", EmojiCategory.SMILEYS, "受伤 绷带 疼 hurt bandage injured"))
        add(e("🤢", EmojiCategory.SMILEYS, "恶心 想吐 不舒服 nauseated sick gross"))
        add(e("🤮", EmojiCategory.SMILEYS, "呕吐 吐了 恶心 vomit puke gross"))
        add(e("🤧", EmojiCategory.SMILEYS, "打喷嚏 感冒 流鼻涕 sneeze cold tissue"))
        add(e("🥵", EmojiCategory.SMILEYS, "热 好热 发烫 出汗 hot sweating heat"))
        add(e("🥶", EmojiCategory.SMILEYS, "冷 好冷 冻僵 freezing cold icy"))
        add(e("🥴", EmojiCategory.SMILEYS, "晕 醉酒 迷糊 woozy drunk dizzy"))
        add(e("😵", EmojiCategory.SMILEYS, "晕 眩晕 眼花 dizzy knocked out"))
        add(e("😵‍💫", EmojiCategory.SMILEYS, "晕 眩晕 懵了 spiral eyes dizzy confused"))
        add(e("🤯", EmojiCategory.SMILEYS, "震惊 炸裂 脑洞 mind blown shocked explode"))
        add(e("🤠", EmojiCategory.SMILEYS, "牛仔 帅 cowboy hat western"))
        add(e("🥳", EmojiCategory.SMILEYS, "庆祝 派对 生日 狂欢 party celebrate birthday"))
        add(e("🥸", EmojiCategory.SMILEYS, "伪装 墨镜 假胡子 disguised incognito"))
        add(e("😎", EmojiCategory.SMILEYS, "酷 墨镜 帅 厉害 cool sunglasses awesome"))
        add(e("🤓", EmojiCategory.SMILEYS, "学霸 眼镜 书呆子 nerd glasses geek smart"))
        add(e("🧐", EmojiCategory.SMILEYS, "观察 侦探 单片眼镜 monocle inspect curious"))
        add(e("😕", EmojiCategory.SMILEYS, "困惑 迷茫 疑惑 confused unsure"))
        add(e("🫤", EmojiCategory.SMILEYS, "无语 犹豫 勉强 diagonal mouth meh skeptical"))
        add(e("😟", EmojiCategory.SMILEYS, "担心 焦虑 忧虑 worried anxious concerned"))
        add(e("🙁", EmojiCategory.SMILEYS, "不开心 难过 委屈 frown sad"))
        add(e("☹️", EmojiCategory.SMILEYS, "不开心 难过 frown sad"))
        add(e("😮", EmojiCategory.SMILEYS, "惊讶 哇 吃惊 open mouth surprised wow"))
        add(e("😯", EmojiCategory.SMILEYS, "吃惊 惊讶 静 hushed surprised"))
        add(e("😲", EmojiCategory.SMILEYS, "震惊 惊讶 惊呆 astonished shocked"))
        add(e("😳", EmojiCategory.SMILEYS, "脸红 震惊 尴尬 害羞 flushed blush embarrassed"))
        add(e("🥺", EmojiCategory.SMILEYS, "委屈 拜托 可怜 眼泪汪汪 pleading puppy eyes please cute"))
        add(e("🥹", EmojiCategory.SMILEYS, "感动 忍住眼泪 委屈 holding back tears touched"))
        add(e("😦", EmojiCategory.SMILEYS, "惊讶 忧虑 frowning open mouth"))
        add(e("😧", EmojiCategory.SMILEYS, "痛苦 难受 anguished"))
        add(e("😨", EmojiCategory.SMILEYS, "害怕 恐惧 吓人 fearful scared afraid"))
        add(e("😰", EmojiCategory.SMILEYS, "焦虑 紧张 冷汗 anxious sweat nervous"))
        add(e("😥", EmojiCategory.SMILEYS, "难过 委屈 叹气 sad relieved sweat"))
        add(e("😢", EmojiCategory.SMILEYS, "哭 难过 流泪 伤心 cry sad tear"))
        add(e("😭", EmojiCategory.SMILEYS, "大哭 哭死 难过 伤心 sob cry sad tears wail"))
        add(e("😱", EmojiCategory.SMILEYS, "尖叫 吓死 惊恐 scream scared horror omg"))
        add(e("😖", EmojiCategory.SMILEYS, "纠结 难受 憋屈 confounded frustrated"))
        add(e("😣", EmojiCategory.SMILEYS, "忍耐 坚持 难受 persevere struggle"))
        add(e("😞", EmojiCategory.SMILEYS, "失望 难过 沮丧 disappointed sad"))
        add(e("😓", EmojiCategory.SMILEYS, "汗 累 压力 downcast sweat tired"))
        add(e("😩", EmojiCategory.SMILEYS, "累 崩溃 疲惫 weary tired exhausted"))
        add(e("😫", EmojiCategory.SMILEYS, "累死 崩溃 困 tired exhausted"))
        add(e("🥱", EmojiCategory.SMILEYS, "打哈欠 困 无聊 yawn sleepy bored"))
        add(e("😤", EmojiCategory.SMILEYS, "生气 哼 傲娇 气呼呼 triumph angry hmph steam"))
        add(e("😡", EmojiCategory.SMILEYS, "生气 愤怒 气死 怒 rage angry mad furious"))
        add(e("😠", EmojiCategory.SMILEYS, "生气 怒 不爽 angry mad grumpy"))
        add(e("🤬", EmojiCategory.SMILEYS, "骂人 爆粗 气炸 swearing cursing furious"))
        add(e("😈", EmojiCategory.SMILEYS, "恶魔 坏笑 调皮 smiling imp devil evil"))
        add(e("👿", EmojiCategory.SMILEYS, "小恶魔 生气 angry devil imp"))
        add(e("💀", EmojiCategory.SMILEYS, "骷髅 笑死 死亡 社死 skull dead skeleton lol"))
        add(e("☠️", EmojiCategory.SMILEYS, "骷髅 危险 毒 skull crossbones danger"))
        add(e("💩", EmojiCategory.SMILEYS, "便便 屎 糟糕 poop crap shit"))
        add(e("🤡", EmojiCategory.SMILEYS, "小丑 搞笑 滑稽 clown fool joker"))
        add(e("👹", EmojiCategory.SMILEYS, "妖怪 鬼 恶鬼 ogre monster demon"))
        add(e("👺", EmojiCategory.SMILEYS, "天狗 妖怪 goblin monster"))
        add(e("👻", EmojiCategory.SMILEYS, "鬼 幽灵 搞怪 万圣节 ghost boo halloween"))
        add(e("👽", EmojiCategory.SMILEYS, "外星人 宇宙 alien ufo space"))
        add(e("👾", EmojiCategory.SMILEYS, "外星怪物 游戏 像素 alien monster game arcade"))
        add(e("🤖", EmojiCategory.SMILEYS, "机器人 AI 科技 robot bot ai tech"))
        add(e("😺", EmojiCategory.SMILEYS, "笑猫 猫咪 开心 grinning cat happy"))
        add(e("😸", EmojiCategory.SMILEYS, "笑猫 猫咪 grin cat"))
        add(e("😹", EmojiCategory.SMILEYS, "笑哭猫 猫咪 joy cat laugh"))
        add(e("😻", EmojiCategory.SMILEYS, "花痴猫 喜欢 猫咪 heart eyes cat love"))
        add(e("😼", EmojiCategory.SMILEYS, "坏笑猫 猫咪 smirk cat"))
        add(e("😽", EmojiCategory.SMILEYS, "亲亲猫 猫咪 kissing cat"))
        add(e("🙀", EmojiCategory.SMILEYS, "惊恐猫 猫咪 weary cat shocked"))
        add(e("😿", EmojiCategory.SMILEYS, "哭猫 难过 猫咪 crying cat sad"))
        add(e("😾", EmojiCategory.SMILEYS, "生气猫 猫咪 pouting cat angry"))
        add(e("🙈", EmojiCategory.SMILEYS, "捂眼 害羞 非礼勿视 see no evil monkey shy"))
        add(e("🙉", EmojiCategory.SMILEYS, "捂耳 不听 非礼勿听 hear no evil monkey"))
        add(e("🙊", EmojiCategory.SMILEYS, "捂嘴 保密 非礼勿言 speak no evil monkey oops"))

        // ==================== 2. PEOPLE & GESTURES (~100) ====================
        add(e("👋", EmojiCategory.PEOPLE, "挥手 你好 再见 拜拜 wave hello hi bye", skin = true))
        add(e("🤚", EmojiCategory.PEOPLE, "手背 举手 停 raised back of hand stop", skin = true))
        add(e("🖐️", EmojiCategory.PEOPLE, "手掌 五 嗨 hand splayed five", skin = true))
        add(e("✋", EmojiCategory.PEOPLE, "举手 停 击掌 raised hand stop high five", skin = true))
        add(e("🖖", EmojiCategory.PEOPLE, "瓦肯举手礼 星际迷航 vulcan salute spock", skin = true))
        add(e("👌", EmojiCategory.PEOPLE, "好的 没问题 OK ok hand perfect good", skin = true))
        add(e("🤌", EmojiCategory.PEOPLE, "捏手 完美 意大利 pinched fingers chef kiss", skin = true))
        add(e("🤏", EmojiCategory.PEOPLE, "一点点 捏 小 pinching hand tiny small", skin = true))
        add(e("✌️", EmojiCategory.PEOPLE, "耶 胜利 剪刀手 和平 victory peace v sign", skin = true))
        add(e("🤞", EmojiCategory.PEOPLE, "祈祷 好运 交叉手指 crossed fingers luck hope", skin = true))
        add(e("🫰", EmojiCategory.PEOPLE, "比心 钱 响指 finger heart snap money", skin = true))
        add(e("🤟", EmojiCategory.PEOPLE, "爱你 摇滚 手势 love you rock sign", skin = true))
        add(e("🤘", EmojiCategory.PEOPLE, "摇滚 酷 手势 rock on metal horns", skin = true))
        add(e("🤙", EmojiCategory.PEOPLE, "666 打电话 酷 call me shaka six", skin = true))
        add(e("👈", EmojiCategory.PEOPLE, "左 指左 point left", skin = true))
        add(e("👉", EmojiCategory.PEOPLE, "右 指右 point right", skin = true))
        add(e("👆", EmojiCategory.PEOPLE, "上 指上 point up", skin = true))
        add(e("👇", EmojiCategory.PEOPLE, "下 指下 point down", skin = true))
        add(e("☝️", EmojiCategory.PEOPLE, "第一 注意 指上 index up one", skin = true))
        add(e("👍", EmojiCategory.PEOPLE, "赞 棒 好 厉害 点赞 牛逼 666 thumbs up good great like ok", skin = true))
        add(e("👎", EmojiCategory.PEOPLE, "踩 不好 差评 thumbs down bad dislike no", skin = true))
        add(e("✊", EmojiCategory.PEOPLE, "拳头 加油 握拳 fist power fight", skin = true))
        add(e("👊", EmojiCategory.PEOPLE, "碰拳 拳头 冲 fist bump punch bro", skin = true))
        add(e("🤛", EmojiCategory.PEOPLE, "左拳 碰拳 left fist bump", skin = true))
        add(e("🤜", EmojiCategory.PEOPLE, "右拳 碰拳 right fist bump", skin = true))
        add(e("👏", EmojiCategory.PEOPLE, "鼓掌 拍手 厉害 恭喜 clap applause bravo congrats", skin = true))
        add(e("🙌", EmojiCategory.PEOPLE, "举双手 万岁 欢呼 太棒了 raising hands yay celebrate", skin = true))
        add(e("🫶", EmojiCategory.PEOPLE, "比心 爱心 喜欢 heart hands love", skin = true))
        add(e("👐", EmojiCategory.PEOPLE, "张开手 拥抱 open hands hug", skin = true))
        add(e("🤲", EmojiCategory.PEOPLE, "捧手 祈祷 palms up together pray", skin = true))
        add(e("🤝", EmojiCategory.PEOPLE, "握手 合作 成交 朋友 handshake deal agree partner", skin = true))
        add(e("🙏", EmojiCategory.PEOPLE, "拜托 感谢 祈祷 谢谢 pray please thank you namaste", skin = true))
        add(e("✍️", EmojiCategory.PEOPLE, "写字 记笔记 签名 writing hand write note", skin = true))
        add(e("💅", EmojiCategory.PEOPLE, "美甲 傲娇 精致 nail polish fabulous sassy", skin = true))
        add(e("🤳", EmojiCategory.PEOPLE, "自拍 拍照 selfie photo", skin = true))
        add(e("💪", EmojiCategory.PEOPLE, "加油 肌肉 强壮 健身 muscle strong gym workout", skin = true))
        add(e("🦾", EmojiCategory.PEOPLE, "机械臂 科幻 强 mechanical arm cyborg"))
        add(e("🦵", EmojiCategory.PEOPLE, "腿 踢 leg kick", skin = true))
        add(e("🦶", EmojiCategory.PEOPLE, "脚 足 foot", skin = true))
        add(e("👂", EmojiCategory.PEOPLE, "耳朵 听 ear listen hear", skin = true))
        add(e("👃", EmojiCategory.PEOPLE, "鼻子 闻 nose smell", skin = true))
        add(e("🧠", EmojiCategory.PEOPLE, "大脑 聪明 思考 brain smart mind think"))
        add(e("👀", EmojiCategory.PEOPLE, "眼睛 围观 看看 吃瓜 eyes look watch see"))
        add(e("👁️", EmojiCategory.PEOPLE, "眼睛 看 eye see"))
        add(e("👅", EmojiCategory.PEOPLE, "舌头 舔 tongue taste"))
        add(e("👄", EmojiCategory.PEOPLE, "嘴唇 亲吻 唇印 lips mouth kiss"))
        add(e("💋", EmojiCategory.PEOPLE, "唇印 吻 么么哒 kiss mark love"))
        add(e("👶", EmojiCategory.PEOPLE, "宝宝 婴儿 小孩 baby infant", skin = true))
        add(e("🧒", EmojiCategory.PEOPLE, "小孩 儿童 child kid", skin = true))
        add(e("👦", EmojiCategory.PEOPLE, "男孩 少年 boy", skin = true))
        add(e("👧", EmojiCategory.PEOPLE, "女孩 少女 girl", skin = true))
        add(e("🧑", EmojiCategory.PEOPLE, "人 成人 person adult", skin = true))
        add(e("👨", EmojiCategory.PEOPLE, "男人 男生 先生 man", skin = true))
        add(e("👩", EmojiCategory.PEOPLE, "女人 女生 女士 woman", skin = true))
        add(e("🧓", EmojiCategory.PEOPLE, "老人 长辈 older person", skin = true))
        add(e("👴", EmojiCategory.PEOPLE, "爷爷 老人 old man grandpa", skin = true))
        add(e("👵", EmojiCategory.PEOPLE, "奶奶 老人 old woman grandma", skin = true))
        add(e("👨‍💻", EmojiCategory.PEOPLE, "程序员 码农 开发 电脑 programmer developer coder tech", skin = true))
        add(e("👩‍💻", EmojiCategory.PEOPLE, "女程序员 码农 开发 电脑 programmer developer coder tech", skin = true))
        add(e("👨‍⚕️", EmojiCategory.PEOPLE, "医生 医师 医院 doctor medical health", skin = true))
        add(e("👩‍⚕️", EmojiCategory.PEOPLE, "女医生 护士 医院 doctor nurse medical", skin = true))
        add(e("👨‍🎓", EmojiCategory.PEOPLE, "学生 毕业 大学生 student graduate", skin = true))
        add(e("👩‍🎓", EmojiCategory.PEOPLE, "女学生 毕业 大学生 student graduate", skin = true))
        add(e("👨‍🏫", EmojiCategory.PEOPLE, "老师 教师 教授 teacher professor", skin = true))
        add(e("👩‍🏫", EmojiCategory.PEOPLE, "女老师 教师 教授 teacher professor", skin = true))
        add(e("👨‍🍳", EmojiCategory.PEOPLE, "厨师 做饭 chef cook", skin = true))
        add(e("👩‍🍳", EmojiCategory.PEOPLE, "女厨师 做饭 chef cook", skin = true))
        add(e("👮", EmojiCategory.PEOPLE, "警察 公安 police officer cop", skin = true))
        add(e("🕵️", EmojiCategory.PEOPLE, "侦探 调查 detective spy", skin = true))
        add(e("👷", EmojiCategory.PEOPLE, "工人 建筑 construction worker", skin = true))
        add(e("🤴", EmojiCategory.PEOPLE, "王子 皇冠 prince royal", skin = true))
        add(e("👸", EmojiCategory.PEOPLE, "公主 女王 princess royal", skin = true))
        add(e("👼", EmojiCategory.PEOPLE, "小天使 宝宝 baby angel", skin = true))
        add(e("🎅", EmojiCategory.PEOPLE, "圣诞老人 圣诞节 santa christmas", skin = true))
        add(e("🧙", EmojiCategory.PEOPLE, "魔法师 巫师 mage wizard magic", skin = true))
        add(e("🦸", EmojiCategory.PEOPLE, "超级英雄 英雄 superhero hero", skin = true))
        add(e("🥷", EmojiCategory.PEOPLE, "忍者 刺客 ninja stealth", skin = true))
        add(e("🙅", EmojiCategory.PEOPLE, "不行 拒绝 叉 no gesture stop", skin = true))
        add(e("🙆", EmojiCategory.PEOPLE, "好的 可以 OK ok gesture", skin = true))
        add(e("💁", EmojiCategory.PEOPLE, "服务 介绍 摊手 tipping hand help info", skin = true))
        add(e("🙋", EmojiCategory.PEOPLE, "举手 我来 提问 raising hand volunteer", skin = true))
        add(e("🙇", EmojiCategory.PEOPLE, "鞠躬 道歉 感谢 bow sorry respect", skin = true))
        add(e("🤦", EmojiCategory.PEOPLE, "捂脸 无语 扶额 facepalm omg sigh", skin = true))
        add(e("🤷", EmojiCategory.PEOPLE, "摊手 无奈 不知道 shrug dunno whatever", skin = true))
        add(e("🚶", EmojiCategory.PEOPLE, "走路 散步 walking walk", skin = true))
        add(e("🏃", EmojiCategory.PEOPLE, "跑步 冲刺 运动 running run jog", skin = true))
        add(e("💃", EmojiCategory.PEOPLE, "跳舞 舞蹈 开心 dancing woman dance party", skin = true))
        add(e("🕺", EmojiCategory.PEOPLE, "跳舞 舞男 开心 dancing man dance party", skin = true))
        add(e("🧘", EmojiCategory.PEOPLE, "瑜伽 冥想 放松 yoga meditation zen", skin = true))
        add(e("👯", EmojiCategory.PEOPLE, "兔女郎 姐妹 跳舞 bunny ears party friends"))
        add(e("🫂", EmojiCategory.PEOPLE, "拥抱 抱抱 安慰 people hugging hug comfort"))
        add(e("💑", EmojiCategory.PEOPLE, "情侣 恋爱 爱情 couple heart love"))
        add(e("👪", EmojiCategory.PEOPLE, "家庭 家人 一家 family parents"))
        add(e("🗣️", EmojiCategory.PEOPLE, "说话 发言 语音 speaking voice talk"))
        add(e("👤", EmojiCategory.PEOPLE, "用户 头像 人像 user profile person"))
        add(e("👥", EmojiCategory.PEOPLE, "群组 团队 大家 users group team people"))
        add(e("👣", EmojiCategory.PEOPLE, "脚印 足迹 footprints steps"))

        // ==================== 3. ANIMALS & NATURE (~95) ====================
        add(e("🐶", EmojiCategory.ANIMALS, "狗 小狗 汪 狗狗 狗头 dog puppy woof pet doge"))
        add(e("🐱", EmojiCategory.ANIMALS, "猫 小猫 喵 猫咪 cat kitty meow pet"))
        add(e("🐭", EmojiCategory.ANIMALS, "老鼠 鼠 小鼠 mouse rat"))
        add(e("🐹", EmojiCategory.ANIMALS, "仓鼠 萌 hamster cute pet"))
        add(e("🐰", EmojiCategory.ANIMALS, "兔子 小兔 兔兔 rabbit bunny"))
        add(e("🦊", EmojiCategory.ANIMALS, "狐狸 聪明 fox"))
        add(e("🐻", EmojiCategory.ANIMALS, "熊 小熊 泰迪熊 bear teddy"))
        add(e("🐼", EmojiCategory.ANIMALS, "熊猫 国宝 大熊猫 panda china cute"))
        add(e("🐻‍❄️", EmojiCategory.ANIMALS, "北极熊 白熊 polar bear"))
        add(e("🐨", EmojiCategory.ANIMALS, "考拉 树袋熊 koala"))
        add(e("🐯", EmojiCategory.ANIMALS, "老虎 虎 tiger"))
        add(e("🦁", EmojiCategory.ANIMALS, "狮子 狮王 lion king"))
        add(e("🐮", EmojiCategory.ANIMALS, "牛 奶牛 牛牛 cow moo"))
        add(e("🐷", EmojiCategory.ANIMALS, "猪 小猪 猪猪 pig oink"))
        add(e("🐽", EmojiCategory.ANIMALS, "猪鼻子 猪 pig nose"))
        add(e("🐸", EmojiCategory.ANIMALS, "青蛙 蛙 frog"))
        add(e("🐵", EmojiCategory.ANIMALS, "猴子 猴 monkey"))
        add(e("🐔", EmojiCategory.ANIMALS, "鸡 公鸡 chicken rooster"))
        add(e("🐧", EmojiCategory.ANIMALS, "企鹅 南极 penguin"))
        add(e("🐦", EmojiCategory.ANIMALS, "小鸟 鸟 bird"))
        add(e("🐤", EmojiCategory.ANIMALS, "小鸡 萌 baby chick"))
        add(e("🦆", EmojiCategory.ANIMALS, "鸭子 小鸭 duck quack"))
        add(e("🦅", EmojiCategory.ANIMALS, "老鹰 雄鹰 eagle"))
        add(e("🦉", EmojiCategory.ANIMALS, "猫头鹰 夜猫子 owl night"))
        add(e("🦇", EmojiCategory.ANIMALS, "蝙蝠 夜晚 bat"))
        add(e("🐺", EmojiCategory.ANIMALS, "狼 灰狼 wolf"))
        add(e("🐗", EmojiCategory.ANIMALS, "野猪 boar"))
        add(e("🐴", EmojiCategory.ANIMALS, "马 小马 horse pony"))
        add(e("🦄", EmojiCategory.ANIMALS, "独角兽 梦幻 unicorn magic"))
        add(e("🐝", EmojiCategory.ANIMALS, "蜜蜂 蜂蜜 勤劳 bee honey"))
        add(e("🐛", EmojiCategory.ANIMALS, "毛毛虫 虫子 bug caterpillar"))
        add(e("🦋", EmojiCategory.ANIMALS, "蝴蝶 美丽 butterfly"))
        add(e("🐌", EmojiCategory.ANIMALS, "蜗牛 慢 snail slow"))
        add(e("🐞", EmojiCategory.ANIMALS, "瓢虫 虫子 ladybug bug"))
        add(e("🐜", EmojiCategory.ANIMALS, "蚂蚁 ant"))
        add(e("🦟", EmojiCategory.ANIMALS, "蚊子 mosquito"))
        add(e("🕷️", EmojiCategory.ANIMALS, "蜘蛛 spider"))
        add(e("🐢", EmojiCategory.ANIMALS, "乌龟 慢 turtle tortoise slow"))
        add(e("🐍", EmojiCategory.ANIMALS, "蛇 snake"))
        add(e("🦎", EmojiCategory.ANIMALS, "蜥蜴 lizard"))
        add(e("🦖", EmojiCategory.ANIMALS, "恐龙 霸王龙 dinosaur trex"))
        add(e("🦕", EmojiCategory.ANIMALS, "恐龙 雷龙 sauropod dinosaur"))
        add(e("🐙", EmojiCategory.ANIMALS, "章鱼 八爪鱼 octopus"))
        add(e("🦑", EmojiCategory.ANIMALS, "鱿鱼 squid"))
        add(e("🦐", EmojiCategory.ANIMALS, "虾 大虾 海鲜 shrimp prawn"))
        add(e("🦞", EmojiCategory.ANIMALS, "龙虾 小龙虾 lobster"))
        add(e("🦀", EmojiCategory.ANIMALS, "螃蟹 大闸蟹 crab"))
        add(e("🐡", EmojiCategory.ANIMALS, "河豚 blowfish"))
        add(e("🐠", EmojiCategory.ANIMALS, "热带鱼 鱼 tropical fish"))
        add(e("🐟", EmojiCategory.ANIMALS, "鱼 摸鱼 fish"))
        add(e("🐬", EmojiCategory.ANIMALS, "海豚 dolphin"))
        add(e("🐳", EmojiCategory.ANIMALS, "鲸鱼 喷水 whale ocean"))
        add(e("🐋", EmojiCategory.ANIMALS, "鲸鱼 大鲸 whale"))
        add(e("🦈", EmojiCategory.ANIMALS, "鲨鱼 shark"))
        add(e("🐊", EmojiCategory.ANIMALS, "鳄鱼 crocodile"))
        add(e("🐆", EmojiCategory.ANIMALS, "豹子 leopard"))
        add(e("🦓", EmojiCategory.ANIMALS, "斑马 zebra"))
        add(e("🐘", EmojiCategory.ANIMALS, "大象 elephant"))
        add(e("🦒", EmojiCategory.ANIMALS, "长颈鹿 giraffe"))
        add(e("🐪", EmojiCategory.ANIMALS, "骆驼 camel"))
        add(e("🐑", EmojiCategory.ANIMALS, "绵羊 羊 sheep"))
        add(e("🦌", EmojiCategory.ANIMALS, "鹿 麋鹿 deer"))
        add(e("🐕", EmojiCategory.ANIMALS, "狗 狗狗 柴犬 狗头 dog doge shiba"))
        add(e("🐩", EmojiCategory.ANIMALS, "贵宾犬 泰迪 poodle dog"))
        add(e("🐈", EmojiCategory.ANIMALS, "猫 猫咪 cat"))
        add(e("🐓", EmojiCategory.ANIMALS, "公鸡 rooster"))
        add(e("🦚", EmojiCategory.ANIMALS, "孔雀 peacock"))
        add(e("🦜", EmojiCategory.ANIMALS, "鹦鹉 parrot"))
        add(e("🦢", EmojiCategory.ANIMALS, "天鹅 swan"))
        add(e("🦩", EmojiCategory.ANIMALS, "火烈鸟 flamingo"))
        add(e("🕊️", EmojiCategory.ANIMALS, "和平鸽 鸽子 dove peace"))
        add(e("🐉", EmojiCategory.ANIMALS, "龙 中国龙 dragon"))
        add(e("🐲", EmojiCategory.ANIMALS, "龙头 龙 dragon face"))
        add(e("🐾", EmojiCategory.ANIMALS, "爪印 猫爪 狗爪 paw prints pet"))
        add(e("🌵", EmojiCategory.ANIMALS, "仙人掌 沙漠 cactus"))
        add(e("🎄", EmojiCategory.ANIMALS, "圣诞树 圣诞节 christmas tree"))
        add(e("🌲", EmojiCategory.ANIMALS, "松树 树 evergreen tree"))
        add(e("🌳", EmojiCategory.ANIMALS, "大树 树 tree nature"))
        add(e("🌴", EmojiCategory.ANIMALS, "棕榈树 椰子树 海滩 palm tree tropical"))
        add(e("🌱", EmojiCategory.ANIMALS, "发芽 嫩芽 成长 seedling sprout"))
        add(e("🌿", EmojiCategory.ANIMALS, "绿叶 植物 草药 herb leaf plant"))
        add(e("🍀", EmojiCategory.ANIMALS, "四叶草 幸运 clover lucky"))
        add(e("🍁", EmojiCategory.ANIMALS, "枫叶 秋天 maple leaf autumn fall"))
        add(e("🍂", EmojiCategory.ANIMALS, "落叶 秋天 fallen leaf autumn"))
        add(e("🍃", EmojiCategory.ANIMALS, "树叶 微风 leaf wind"))
        add(e("💐", EmojiCategory.ANIMALS, "花束 鲜花 礼物 bouquet flowers"))
        add(e("🌷", EmojiCategory.ANIMALS, "郁金香 花 tulip flower"))
        add(e("🌹", EmojiCategory.ANIMALS, "玫瑰 玫瑰花 浪漫 爱 rose flower love"))
        add(e("🥀", EmojiCategory.ANIMALS, "枯萎 凋谢 伤心 wilted flower sad"))
        add(e("🌺", EmojiCategory.ANIMALS, "芙蓉花 花 hibiscus flower"))
        add(e("🌸", EmojiCategory.ANIMALS, "樱花 春天 花 cherry blossom sakura spring"))
        add(e("🌼", EmojiCategory.ANIMALS, "雏菊 小花 blossom flower"))
        add(e("🌻", EmojiCategory.ANIMALS, "向日葵 阳光 花 sunflower sun"))
        add(e("☀️", EmojiCategory.ANIMALS, "太阳 晴天 阳光 sun sunny bright"))
        add(e("🌤️", EmojiCategory.ANIMALS, "多云 转晴 太阳 partly sunny cloud"))
        add(e("☁️", EmojiCategory.ANIMALS, "云 多云 阴天 cloud cloudy"))
        add(e("🌧️", EmojiCategory.ANIMALS, "下雨 雨天 rain rainy"))
        add(e("⛈️", EmojiCategory.ANIMALS, "雷雨 暴雨 闪电 storm thunder rain"))
        add(e("🌩️", EmojiCategory.ANIMALS, "闪电 打雷 lightning storm"))
        add(e("❄️", EmojiCategory.ANIMALS, "雪花 下雪 冬天 冷 snowflake snow winter cold"))
        add(e("⛄", EmojiCategory.ANIMALS, "雪人 冬天 snowman winter"))
        add(e("🌈", EmojiCategory.ANIMALS, "彩虹 美好 rainbow color"))
        add(e("🌙", EmojiCategory.ANIMALS, "月亮 晚安 夜晚 moon night goodnight"))
        add(e("⭐", EmojiCategory.ANIMALS, "星星 收藏 好评 star favorite"))
        add(e("🌟", EmojiCategory.ANIMALS, "闪亮 星星 棒 glowing star shine"))
        add(e("✨", EmojiCategory.ANIMALS, "闪闪发光 魔法 精致 亮点 sparkles magic shine"))
        add(e("⚡", EmojiCategory.ANIMALS, "闪电 快 充电 能量 zap lightning fast energy"))
        add(e("🔥", EmojiCategory.ANIMALS, "火 热 热门 厉害 燃 fire hot lit flame"))
        add(e("💧", EmojiCategory.ANIMALS, "水滴 汗 眼泪 droplet water"))
        add(e("🌊", EmojiCategory.ANIMALS, "海浪 大海 冲浪 wave ocean sea"))

        // ==================== 4. FOOD & DRINK (~90) ====================
        add(e("🍏", EmojiCategory.FOOD, "青苹果 苹果 水果 green apple fruit"))
        add(e("🍎", EmojiCategory.FOOD, "红苹果 苹果 水果 red apple fruit"))
        add(e("🍐", EmojiCategory.FOOD, "梨 水果 pear fruit"))
        add(e("🍊", EmojiCategory.FOOD, "橘子 橙子 水果 orange tangerine fruit"))
        add(e("🍋", EmojiCategory.FOOD, "柠檬 酸 水果 lemon sour fruit"))
        add(e("🍌", EmojiCategory.FOOD, "香蕉 水果 banana fruit"))
        add(e("🍉", EmojiCategory.FOOD, "西瓜 吃瓜 夏天 水果 watermelon summer fruit"))
        add(e("🍇", EmojiCategory.FOOD, "葡萄 提子 水果 grapes fruit"))
        add(e("🍓", EmojiCategory.FOOD, "草莓 水果 甜 strawberry fruit"))
        add(e("🫐", EmojiCategory.FOOD, "蓝莓 水果 blueberry fruit"))
        add(e("🍈", EmojiCategory.FOOD, "哈密瓜 甜瓜 melon fruit"))
        add(e("🍒", EmojiCategory.FOOD, "樱桃 车厘子 水果 cherry fruit"))
        add(e("🍑", EmojiCategory.FOOD, "桃子 水蜜桃 水果 peach fruit"))
        add(e("🥭", EmojiCategory.FOOD, "芒果 水果 mango fruit"))
        add(e("🍍", EmojiCategory.FOOD, "菠萝 凤梨 水果 pineapple fruit"))
        add(e("🥥", EmojiCategory.FOOD, "椰子 水果 coconut"))
        add(e("🥝", EmojiCategory.FOOD, "猕猴桃 奇异果 kiwi fruit"))
        add(e("🍅", EmojiCategory.FOOD, "番茄 西红柿 tomato"))
        add(e("🥑", EmojiCategory.FOOD, "牛油果 健康 avocado"))
        add(e("🥦", EmojiCategory.FOOD, "西兰花 蔬菜 broccoli vegetable"))
        add(e("🌽", EmojiCategory.FOOD, "玉米 corn"))
        add(e("🌶️", EmojiCategory.FOOD, "辣椒 辣 hot pepper spicy"))
        add(e("🥕", EmojiCategory.FOOD, "胡萝卜 carrot"))
        add(e("🥔", EmojiCategory.FOOD, "土豆 马铃薯 potato"))
        add(e("🍞", EmojiCategory.FOOD, "面包 早餐 bread toast"))
        add(e("🥐", EmojiCategory.FOOD, "牛角包 可颂 面包 croissant bakery"))
        add(e("🥖", EmojiCategory.FOOD, "法棍 面包 baguette bread"))
        add(e("🥨", EmojiCategory.FOOD, "椒盐卷饼 pretzel"))
        add(e("🧀", EmojiCategory.FOOD, "奶酪 芝士 cheese"))
        add(e("🥚", EmojiCategory.FOOD, "鸡蛋 蛋 egg"))
        add(e("🍳", EmojiCategory.FOOD, "煎蛋 荷包蛋 早餐 fried egg cooking breakfast"))
        add(e("🥞", EmojiCategory.FOOD, "松饼 煎饼 早餐 pancakes breakfast"))
        add(e("🧇", EmojiCategory.FOOD, "华夫饼 早餐 waffle"))
        add(e("🥓", EmojiCategory.FOOD, "培根 烤肉 bacon"))
        add(e("🥩", EmojiCategory.FOOD, "牛排 肉 steak meat"))
        add(e("🍗", EmojiCategory.FOOD, "鸡腿 炸鸡 烤鸡 chicken leg poultry"))
        add(e("🍖", EmojiCategory.FOOD, "烤肉 肉骨头 meat bone"))
        add(e("🌭", EmojiCategory.FOOD, "热狗 快餐 hot dog"))
        add(e("🍔", EmojiCategory.FOOD, "汉堡 汉堡包 快餐 burger hamburger fast food"))
        add(e("🍟", EmojiCategory.FOOD, "薯条 快餐 fries french fries"))
        add(e("🍕", EmojiCategory.FOOD, "披萨 意式 pizza"))
        add(e("🥪", EmojiCategory.FOOD, "三明治 午餐 sandwich lunch"))
        add(e("🌮", EmojiCategory.FOOD, "塔可 墨西哥卷 taco"))
        add(e("🌯", EmojiCategory.FOOD, "卷饼 burrito wrap"))
        add(e("🥗", EmojiCategory.FOOD, "沙拉 轻食 减脂 salad healthy"))
        add(e("🍲", EmojiCategory.FOOD, "火锅 炖菜 汤锅 hotpot stew pot"))
        add(e("🫕", EmojiCategory.FOOD, "火锅 奶酪锅 fondue"))
        add(e("🥣", EmojiCategory.FOOD, "粥 麦片 碗 bowl cereal porridge"))
        add(e("🍿", EmojiCategory.FOOD, "爆米花 电影 吃瓜 popcorn movie snack"))
        add(e("🍱", EmojiCategory.FOOD, "便当 盒饭 午餐 bento box lunch"))
        add(e("🍘", EmojiCategory.FOOD, "米饼 仙贝 rice cracker"))
        add(e("🍙", EmojiCategory.FOOD, "饭团 寿司 rice ball onigiri"))
        add(e("🍚", EmojiCategory.FOOD, "米饭 干饭 白饭 rice meal"))
        add(e("🍛", EmojiCategory.FOOD, "咖喱饭 咖喱 curry rice"))
        add(e("🍜", EmojiCategory.FOOD, "拉面 面条 米粉 吃面 ramen noodles"))
        add(e("🍝", EmojiCategory.FOOD, "意大利面 意面 spaghetti pasta"))
        add(e("🍠", EmojiCategory.FOOD, "烤红薯 地瓜 sweet potato"))
        add(e("🍢", EmojiCategory.FOOD, "关东煮 串串 oden skewer"))
        add(e("🍣", EmojiCategory.FOOD, "寿司 日料 sushi japanese"))
        add(e("🍤", EmojiCategory.FOOD, "天妇罗 炸虾 fried shrimp tempura"))
        add(e("🥟", EmojiCategory.FOOD, "饺子 水饺 锅贴 过年 dumpling jiaozi"))
        add(e("🥠", EmojiCategory.FOOD, "幸运饼干 fortune cookie"))
        add(e("🥡", EmojiCategory.FOOD, "外卖 打包盒 takeout box"))
        add(e("🍦", EmojiCategory.FOOD, "冰淇淋 甜筒 冰激凌 ice cream cone"))
        add(e("🍧", EmojiCategory.FOOD, "刨冰 沙冰 shaved ice"))
        add(e("🍨", EmojiCategory.FOOD, "冰淇淋 甜点 ice cream"))
        add(e("🍩", EmojiCategory.FOOD, "甜甜圈 甜点 donut doughnut"))
        add(e("🍪", EmojiCategory.FOOD, "曲奇 饼干 cookie biscuit"))
        add(e("🎂", EmojiCategory.FOOD, "生日蛋糕 生日 蛋糕 庆祝 birthday cake party"))
        add(e("🍰", EmojiCategory.FOOD, "蛋糕 甜点 下午茶 cake shortcake dessert"))
        add(e("🧁", EmojiCategory.FOOD, "纸杯蛋糕 甜点 cupcake dessert"))
        add(e("🥧", EmojiCategory.FOOD, "派 蛋挞 pie"))
        add(e("🍫", EmojiCategory.FOOD, "巧克力 甜 chocolate sweet"))
        add(e("🍬", EmojiCategory.FOOD, "糖果 糖 candy sweet"))
        add(e("🍭", EmojiCategory.FOOD, "棒棒糖 糖果 lollipop candy"))
        add(e("🍮", EmojiCategory.FOOD, "布丁 甜点 pudding custard"))
        add(e("🍯", EmojiCategory.FOOD, "蜂蜜 甜 honey"))
        add(e("🥛", EmojiCategory.FOOD, "牛奶 饮品 milk glass"))
        add(e("☕", EmojiCategory.FOOD, "咖啡 美式 拿铁 提神 下午茶 coffee cafe espresso latte"))
        add(e("🫖", EmojiCategory.FOOD, "茶壶 喝茶 teapot tea"))
        add(e("🍵", EmojiCategory.FOOD, "绿茶 抹茶 喝茶 tea matcha green tea"))
        add(e("🧋", EmojiCategory.FOOD, "奶茶 珍珠奶茶 喝奶茶 bubble tea boba milk tea"))
        add(e("🧃", EmojiCategory.FOOD, "果汁 饮料 juice box drink"))
        add(e("🥤", EmojiCategory.FOOD, "可乐 汽水 饮料 soda cup drink"))
        add(e("🍺", EmojiCategory.FOOD, "啤酒 喝酒 干杯 beer drink pub"))
        add(e("🍻", EmojiCategory.FOOD, "干杯 啤酒 聚会 cheers beers party"))
        add(e("🥂", EmojiCategory.FOOD, "干杯 香槟 庆祝 聚会 champagne toast cheers"))
        add(e("🍷", EmojiCategory.FOOD, "红酒 葡萄酒 wine glass"))
        add(e("🥃", EmojiCategory.FOOD, "威士忌 洋酒 whiskey tumbler"))
        add(e("🍸", EmojiCategory.FOOD, "鸡尾酒 酒吧 cocktail martini"))
        add(e("🍹", EmojiCategory.FOOD, "热带饮料 鸡尾酒 tropical drink"))
        add(e("🧊", EmojiCategory.FOOD, "冰块 冷 ice cube"))
        add(e("🥢", EmojiCategory.FOOD, "筷子 吃饭 chopsticks"))
        add(e("🍽️", EmojiCategory.FOOD, "餐具 吃饭 餐厅 plate fork knife dining"))

        // ==================== 5. TRAVEL & PLACES (~65) ====================
        add(e("🌍", EmojiCategory.TRAVEL, "地球 世界 全球 earth globe world"))
        add(e("🌎", EmojiCategory.TRAVEL, "地球 世界 美洲 earth globe americas"))
        add(e("🌏", EmojiCategory.TRAVEL, "地球 世界 亚洲 中国 earth globe asia"))
        add(e("🗺️", EmojiCategory.TRAVEL, "世界地图 地图 旅游 world map travel"))
        add(e("🧭", EmojiCategory.TRAVEL, "指南针 方向 导航 compass navigation"))
        add(e("🏔️", EmojiCategory.TRAVEL, "雪山 高山 登山 snow mountain"))
        add(e("⛰️", EmojiCategory.TRAVEL, "山 爬山 mountain hiking"))
        add(e("🌋", EmojiCategory.TRAVEL, "火山 爆发 volcano"))
        add(e("🏕️", EmojiCategory.TRAVEL, "露营 野营 帐篷 camping tent"))
        add(e("🏖️", EmojiCategory.TRAVEL, "海滩 度假 旅游 beach vacation"))
        add(e("🏝️", EmojiCategory.TRAVEL, "海岛 孤岛 度假 island tropical"))
        add(e("🏜️", EmojiCategory.TRAVEL, "沙漠 desert"))
        add(e("🏟️", EmojiCategory.TRAVEL, "体育场 演唱会 球场 stadium arena"))
        add(e("🏛️", EmojiCategory.TRAVEL, "博物馆 古建筑 museum classical"))
        add(e("🏠", EmojiCategory.TRAVEL, "家 房子 回家 house home"))
        add(e("🏡", EmojiCategory.TRAVEL, "花园房子 家 home garden"))
        add(e("🏢", EmojiCategory.TRAVEL, "写字楼 公司 上班 office building work"))
        add(e("🏥", EmojiCategory.TRAVEL, "医院 医疗 hospital medical"))
        add(e("🏦", EmojiCategory.TRAVEL, "银行 金融 bank finance"))
        add(e("🏨", EmojiCategory.TRAVEL, "酒店 宾馆 住宿 hotel stay"))
        add(e("🏪", EmojiCategory.TRAVEL, "便利店 商店 store shop"))
        add(e("🏫", EmojiCategory.TRAVEL, "学校 上学 school"))
        add(e("🏬", EmojiCategory.TRAVEL, "商场 购物中心 mall department store"))
        add(e("🏯", EmojiCategory.TRAVEL, "城堡 古城 castle"))
        add(e("🏰", EmojiCategory.TRAVEL, "城堡 童话 european castle"))
        add(e("🗼", EmojiCategory.TRAVEL, "东京塔 铁塔 tower tokyo"))
        add(e("🗽", EmojiCategory.TRAVEL, "自由女神 纽约 statue of liberty"))
        add(e("⛩️", EmojiCategory.TRAVEL, "神社 鸟居 日本 shrine torii"))
        add(e("⛲", EmojiCategory.TRAVEL, "喷泉 公园 fountain"))
        add(e("⛺", EmojiCategory.TRAVEL, "帐篷 露营 tent camp"))
        add(e("🌁", EmojiCategory.TRAVEL, "雾 桥 foggy"))
        add(e("🌃", EmojiCategory.TRAVEL, "夜景 城市 夜晚 night city stars"))
        add(e("🏙️", EmojiCategory.TRAVEL, "城市 都市 高楼 cityscape skyline"))
        add(e("🌄", EmojiCategory.TRAVEL, "日出 早晨 山 sunrise morning"))
        add(e("🌅", EmojiCategory.TRAVEL, "日出 日落 海边 sunrise sunset"))
        add(e("🌆", EmojiCategory.TRAVEL, "黄昏 夕阳 城市 dusk sunset city"))
        add(e("🌇", EmojiCategory.TRAVEL, "日落 晚霞 sunset"))
        add(e("🌉", EmojiCategory.TRAVEL, "夜桥 大桥 bridge night"))
        add(e("🚗", EmojiCategory.TRAVEL, "汽车 开车 轿车 car drive auto"))
        add(e("🚕", EmojiCategory.TRAVEL, "出租车 打车 的士 taxi cab"))
        add(e("🚙", EmojiCategory.TRAVEL, "越野车 SUV 汽车 suv car"))
        add(e("🚌", EmojiCategory.TRAVEL, "公交车 巴士 大巴 bus transit"))
        add(e("🚎", EmojiCategory.TRAVEL, "电车 无轨电车 trolleybus"))
        add(e("🏎️", EmojiCategory.TRAVEL, "赛车 跑车 速度 race car f1 fast"))
        add(e("🚓", EmojiCategory.TRAVEL, "警车 警察 police car"))
        add(e("🚑", EmojiCategory.TRAVEL, "救护车 急救 ambulance"))
        add(e("🚒", EmojiCategory.TRAVEL, "消防车 火警 fire engine"))
        add(e("🚚", EmojiCategory.TRAVEL, "货车 快递 物流 delivery truck"))
        add(e("🚲", EmojiCategory.TRAVEL, "自行车 单车 骑行 bicycle bike cycling"))
        add(e("🛵", EmojiCategory.TRAVEL, "电动车 摩托 骑车 scooter moped"))
        add(e("🏍️", EmojiCategory.TRAVEL, "摩托车 机车 motorcycle"))
        add(e("🚆", EmojiCategory.TRAVEL, "火车 高铁 铁路 train railway"))
        add(e("🚄", EmojiCategory.TRAVEL, "高铁 动车 子弹头 high speed train bullet"))
        add(e("🚇", EmojiCategory.TRAVEL, "地铁 通勤 metro subway"))
        add(e("✈️", EmojiCategory.TRAVEL, "飞机 航班 出差 旅游 旅行 airplane plane flight travel"))
        add(e("🛫", EmojiCategory.TRAVEL, "起飞 航班 出发 departure flight takeoff"))
        add(e("🛬", EmojiCategory.TRAVEL, "降落 到达 航班 arrival landing flight"))
        add(e("🚀", EmojiCategory.TRAVEL, "火箭 发射 起飞 航天 冲 rocket launch space boost"))
        add(e("🛸", EmojiCategory.TRAVEL, "飞碟 外星人 ufo spaceship"))
        add(e("🚁", EmojiCategory.TRAVEL, "直升机 helicopter"))
        add(e("⛵", EmojiCategory.TRAVEL, "帆船 出海 sailboat"))
        add(e("🚢", EmojiCategory.TRAVEL, "轮船 邮轮 船 ship cruise"))
        add(e("⚓", EmojiCategory.TRAVEL, "船锚 航海 anchor"))
        add(e("⛽", EmojiCategory.TRAVEL, "加油站 加油 fuel gas"))
        add(e("🚦", EmojiCategory.TRAVEL, "红绿灯 交通信号 traffic light"))
        add(e("🚧", EmojiCategory.TRAVEL, "施工 维修 建设 construction wip"))

        // ==================== 6. ACTIVITIES & SPORTS (~65) ====================
        add(e("🎉", EmojiCategory.ACTIVITIES, "庆祝 恭喜 派对 撒花 快乐 party popper tada celebrate congrats"))
        add(e("🎊", EmojiCategory.ACTIVITIES, "彩带 庆祝 喜庆 confetti celebrate"))
        add(e("🎈", EmojiCategory.ACTIVITIES, "气球 生日 派对 balloon birthday party"))
        add(e("🎁", EmojiCategory.ACTIVITIES, "礼物 礼品 惊喜 生日 gift present surprise"))
        add(e("🎀", EmojiCategory.ACTIVITIES, "蝴蝶结 礼物 可爱 ribbon bow"))
        add(e("🧧", EmojiCategory.ACTIVITIES, "红包 过年 恭喜发财 压岁钱 red envelope hongbao lucky money"))
        add(e("🏮", EmojiCategory.ACTIVITIES, "灯笼 元宵 中秋 春节 lantern festival"))
        add(e("🎆", EmojiCategory.ACTIVITIES, "烟花 跨年 庆祝 新年 fireworks celebration"))
        add(e("🎇", EmojiCategory.ACTIVITIES, "烟花 仙女棒 sparkler"))
        add(e("🧨", EmojiCategory.ACTIVITIES, "鞭炮 过年 春节 firecracker"))
        add(e("🎃", EmojiCategory.ACTIVITIES, "南瓜灯 万圣节 pumpkin halloween"))
        add(e("🏆", EmojiCategory.ACTIVITIES, "奖杯 冠军 第一 胜利 trophy winner champion award"))
        add(e("🥇", EmojiCategory.ACTIVITIES, "金牌 第一名 冠军 gold medal first"))
        add(e("🥈", EmojiCategory.ACTIVITIES, "银牌 第二名 silver medal second"))
        add(e("🥉", EmojiCategory.ACTIVITIES, "铜牌 第三名 bronze medal third"))
        add(e("🏅", EmojiCategory.ACTIVITIES, "奖牌 荣誉 medal sports"))
        add(e("🎖️", EmojiCategory.ACTIVITIES, "勋章 荣誉 military medal"))
        add(e("⚽", EmojiCategory.ACTIVITIES, "足球 世界杯 运动 soccer football ball"))
        add(e("🏀", EmojiCategory.ACTIVITIES, "篮球 运动 NBA basketball ball"))
        add(e("🏈", EmojiCategory.ACTIVITIES, "橄榄球 美式足球 football"))
        add(e("⚾", EmojiCategory.ACTIVITIES, "棒球 baseball"))
        add(e("🥎", EmojiCategory.ACTIVITIES, "垒球 softball"))
        add(e("🎾", EmojiCategory.ACTIVITIES, "网球 tennis"))
        add(e("🏐", EmojiCategory.ACTIVITIES, "排球 volleyball"))
        add(e("🏉", EmojiCategory.ACTIVITIES, "橄榄球 rugby"))
        add(e("🥏", EmojiCategory.ACTIVITIES, "飞盘 运动 frisbee"))
        add(e("🎱", EmojiCategory.ACTIVITIES, "台球 桌球 八球 billiards pool"))
        add(e("🏓", EmojiCategory.ACTIVITIES, "乒乓球 国球 ping pong table tennis"))
        add(e("🏸", EmojiCategory.ACTIVITIES, "羽毛球 badminton"))
        add(e("🏒", EmojiCategory.ACTIVITIES, "冰球 ice hockey"))
        add(e("⛳", EmojiCategory.ACTIVITIES, "高尔夫 golf"))
        add(e("🏹", EmojiCategory.ACTIVITIES, "射箭 弓箭 archery bow"))
        add(e("🎣", EmojiCategory.ACTIVITIES, "钓鱼 摸鱼 fishing"))
        add(e("🥊", EmojiCategory.ACTIVITIES, "拳击 格斗 boxing glove"))
        add(e("🥋", EmojiCategory.ACTIVITIES, "武术 柔道 跆拳道 martial arts"))
        add(e("⛸️", EmojiCategory.ACTIVITIES, "滑冰 溜冰 ice skate"))
        add(e("🎿", EmojiCategory.ACTIVITIES, "滑雪 冬天 ski skiing"))
        add(e("🏂", EmojiCategory.ACTIVITIES, "单板滑雪 snowboard"))
        add(e("🏋️", EmojiCategory.ACTIVITIES, "举重 健身 力量 weightlifting gym", skin = true))
        add(e("🚴", EmojiCategory.ACTIVITIES, "骑行 自行车 运动 cycling bike", skin = true))
        add(e("🏊", EmojiCategory.ACTIVITIES, "游泳 运动 swimming swim", skin = true))
        add(e("🏄", EmojiCategory.ACTIVITIES, "冲浪 海边 surfing surf", skin = true))
        add(e("🎯", EmojiCategory.ACTIVITIES, "目标 靶心 精准 命中 target bullseye goal direct hit"))
        add(e("🎳", EmojiCategory.ACTIVITIES, "保龄球 bowling"))
        add(e("🎮", EmojiCategory.ACTIVITIES, "游戏 手柄 电竞 打游戏 video game controller gaming"))
        add(e("🕹️", EmojiCategory.ACTIVITIES, "摇杆 街机 游戏 joystick arcade"))
        add(e("🎲", EmojiCategory.ACTIVITIES, "骰子 运气 游戏 dice game random"))
        add(e("🧩", EmojiCategory.ACTIVITIES, "拼图 益智 插件 puzzle piece"))
        add(e("♟️", EmojiCategory.ACTIVITIES, "国际象棋 下棋 chess"))
        add(e("🀄", EmojiCategory.ACTIVITIES, "麻将 红中 打麻将 mahjong"))
        add(e("🃏", EmojiCategory.ACTIVITIES, "扑克 小丑 鬼牌 joker card"))
        add(e("🎭", EmojiCategory.ACTIVITIES, "戏剧 表演 面具 theater drama masks"))
        add(e("🎨", EmojiCategory.ACTIVITIES, "画画 艺术 调色板 设计 art palette paint design"))
        add(e("🎬", EmojiCategory.ACTIVITIES, "电影 拍戏 场记板 movie clapper film"))
        add(e("🎤", EmojiCategory.ACTIVITIES, "麦克风 K歌 唱歌 语音 microphone mic sing karaoke"))
        add(e("🎧", EmojiCategory.ACTIVITIES, "耳机 听歌 音乐 headphones music audio"))
        add(e("🎼", EmojiCategory.ACTIVITIES, "乐谱 音乐 曲谱 musical score"))
        add(e("🎹", EmojiCategory.ACTIVITIES, "钢琴 键盘 音乐 piano keyboard music"))
        add(e("🥁", EmojiCategory.ACTIVITIES, "鼓 架子鼓 节奏 drum"))
        add(e("🎷", EmojiCategory.ACTIVITIES, "萨克斯 爵士 saxophone jazz"))
        add(e("🎺", EmojiCategory.ACTIVITIES, "小号 乐器 trumpet"))
        add(e("🎸", EmojiCategory.ACTIVITIES, "吉他 摇滚 音乐 guitar rock music"))
        add(e("🎻", EmojiCategory.ACTIVITIES, "小提琴 古典 violin"))
        add(e("🎵", EmojiCategory.ACTIVITIES, "音符 音乐 歌 music note song"))
        add(e("🎶", EmojiCategory.ACTIVITIES, "音符 音乐 旋律 music notes melody"))

        // ==================== 7. OBJECTS (~105) ====================
        add(e("📱", EmojiCategory.OBJECTS, "手机 智能手机 移动 phone mobile smartphone"))
        add(e("📲", EmojiCategory.OBJECTS, "手机 来电 发消息 mobile arrow"))
        add(e("☎️", EmojiCategory.OBJECTS, "电话 座机 telephone call"))
        add(e("📞", EmojiCategory.OBJECTS, "电话 听筒 打电话 phone call receiver"))
        add(e("💻", EmojiCategory.OBJECTS, "电脑 笔记本 办公 写代码 laptop computer pc mac"))
        add(e("🖥️", EmojiCategory.OBJECTS, "台式电脑 显示器 屏幕 desktop monitor screen"))
        add(e("🖨️", EmojiCategory.OBJECTS, "打印机 打印 printer"))
        add(e("⌨️", EmojiCategory.OBJECTS, "键盘 打字 输入法 keyboard typing"))
        add(e("🖱️", EmojiCategory.OBJECTS, "鼠标 电脑 mouse"))
        add(e("💾", EmojiCategory.OBJECTS, "保存 软盘 存储 save floppy disk"))
        add(e("💿", EmojiCategory.OBJECTS, "光盘 CD 音乐 cd disc"))
        add(e("📀", EmojiCategory.OBJECTS, "DVD 光盘 dvd"))
        add(e("🔋", EmojiCategory.OBJECTS, "电池 电量 满电 battery power"))
        add(e("🪫", EmojiCategory.OBJECTS, "低电量 没电 low battery"))
        add(e("🔌", EmojiCategory.OBJECTS, "插头 充电 电源 plug power"))
        add(e("📷", EmojiCategory.OBJECTS, "相机 拍照 摄影 camera photo"))
        add(e("📸", EmojiCategory.OBJECTS, "拍照 闪光灯 相机 camera flash photo"))
        add(e("📹", EmojiCategory.OBJECTS, "摄像机 视频 录像 video camera"))
        add(e("🎥", EmojiCategory.OBJECTS, "电影 摄影机 movie camera"))
        add(e("📺", EmojiCategory.OBJECTS, "电视 看剧 综艺 tv television"))
        add(e("📻", EmojiCategory.OBJECTS, "收音机 广播 radio"))
        add(e("⏰", EmojiCategory.OBJECTS, "闹钟 起床 提醒 时间 alarm clock wake up"))
        add(e("⏱️", EmojiCategory.OBJECTS, "秒表 计时 stopwatch timer"))
        add(e("⏲️", EmojiCategory.OBJECTS, "定时器 倒计时 timer clock"))
        add(e("⌛", EmojiCategory.OBJECTS, "沙漏 等待 时间 hourglass wait time"))
        add(e("⏳", EmojiCategory.OBJECTS, "沙漏 计时 等待 hourglass flowing time"))
        add(e("⌚", EmojiCategory.OBJECTS, "手表 时间 watch time"))
        add(e("📡", EmojiCategory.OBJECTS, "卫星 信号 天线 satellite antenna signal"))
        add(e("💡", EmojiCategory.OBJECTS, "灯泡 灵感 想法 主意 提示 bulb idea tip light"))
        add(e("🔦", EmojiCategory.OBJECTS, "手电筒 照明 flashlight"))
        add(e("🕯️", EmojiCategory.OBJECTS, "蜡烛 祈福 浪漫 candle"))
        add(e("💰", EmojiCategory.OBJECTS, "钱袋 发财 钱 财富 money bag rich cash"))
        add(e("💴", EmojiCategory.OBJECTS, "人民币 日元 钞票 钱 yen rmb money"))
        add(e("💵", EmojiCategory.OBJECTS, "美元 钞票 钱 dollar cash money"))
        add(e("💶", EmojiCategory.OBJECTS, "欧元 钱 euro money"))
        add(e("💷", EmojiCategory.OBJECTS, "英镑 钱 pound money"))
        add(e("💸", EmojiCategory.OBJECTS, "花钱 飞走的钱 剁手 穷 没钱 money wings spend broke"))
        add(e("💳", EmojiCategory.OBJECTS, "银行卡 信用卡 刷卡 credit card payment"))
        add(e("🪙", EmojiCategory.OBJECTS, "硬币 金币 coin"))
        add(e("💎", EmojiCategory.OBJECTS, "钻石 宝石 珍贵 gem diamond jewel"))
        add(e("⚖️", EmojiCategory.OBJECTS, "天平 公平 法律 balance scale justice"))
        add(e("🔧", EmojiCategory.OBJECTS, "扳手 工具 修复 设置 wrench tool fix"))
        add(e("🔨", EmojiCategory.OBJECTS, "锤子 工具 敲 hammer tool build"))
        add(e("🛠️", EmojiCategory.OBJECTS, "工具 维修 维护 tools repair"))
        add(e("⚙️", EmojiCategory.OBJECTS, "齿轮 设置 配置 系统 gear settings config"))
        add(e("🧰", EmojiCategory.OBJECTS, "工具箱 装备 toolbox"))
        add(e("🧲", EmojiCategory.OBJECTS, "磁铁 吸引 magnet"))
        add(e("🔬", EmojiCategory.OBJECTS, "显微镜 科研 实验 microscope science"))
        add(e("🔭", EmojiCategory.OBJECTS, "望远镜 天文 探索 telescope space"))
        add(e("🧪", EmojiCategory.OBJECTS, "试管 实验 化学 test tube lab"))
        add(e("🧬", EmojiCategory.OBJECTS, "DNA 基因 生物 dna biology"))
        add(e("💊", EmojiCategory.OBJECTS, "药 吃药 胶囊 pill medicine"))
        add(e("💉", EmojiCategory.OBJECTS, "打针 疫苗 注射器 syringe vaccine"))
        add(e("🩹", EmojiCategory.OBJECTS, "创可贴 贴 治疗 bandage"))
        add(e("🩺", EmojiCategory.OBJECTS, "听诊器 医生 体检 stethoscope doctor"))
        add(e("🔑", EmojiCategory.OBJECTS, "钥匙 密码 关键 key password secret"))
        add(e("🗝️", EmojiCategory.OBJECTS, "古钥匙 密钥 old key"))
        add(e("🔒", EmojiCategory.OBJECTS, "锁 锁定 安全 隐私 lock secure private"))
        add(e("🔓", EmojiCategory.OBJECTS, "解锁 开锁 开放 unlock open"))
        add(e("🛡️", EmojiCategory.OBJECTS, "盾牌 保护 安全 防御 shield security protect"))
        add(e("⚔️", EmojiCategory.OBJECTS, "双剑 战斗 对决 swords battle"))
        add(e("💣", EmojiCategory.OBJECTS, "炸弹 爆炸 雷 bomb explode"))
        add(e("📦", EmojiCategory.OBJECTS, "包裹 快递 盒子 package box parcel"))
        add(e("📧", EmojiCategory.OBJECTS, "邮件 邮箱 电子邮箱 email mail"))
        add(e("📨", EmojiCategory.OBJECTS, "收件 邮件 incoming mail"))
        add(e("📩", EmojiCategory.OBJECTS, "发邮件 邮件 envelope send"))
        add(e("✉️", EmojiCategory.OBJECTS, "信封 邮件 写信 envelope letter mail"))
        add(e("📮", EmojiCategory.OBJECTS, "邮筒 寄信 postbox mail"))
        add(e("📝", EmojiCategory.OBJECTS, "笔记 备忘录 记录 写 memo note write edit"))
        add(e("📄", EmojiCategory.OBJECTS, "文档 文件 页面 page document file"))
        add(e("📃", EmojiCategory.OBJECTS, "文件 卷页 document"))
        add(e("📑", EmojiCategory.OBJECTS, "书签 标签 文档 bookmark tabs"))
        add(e("📊", EmojiCategory.OBJECTS, "柱状图 数据 图表 统计 bar chart stats data"))
        add(e("📈", EmojiCategory.OBJECTS, "上涨 增长 趋势 图表 chart increasing growth up"))
        add(e("📉", EmojiCategory.OBJECTS, "下跌 下降 趋势 图表 chart decreasing down"))
        add(e("📋", EmojiCategory.OBJECTS, "剪贴板 清单 列表 clipboard list"))
        add(e("📅", EmojiCategory.OBJECTS, "日历 日期 日程 calendar date schedule"))
        add(e("📆", EmojiCategory.OBJECTS, "日历 日期 tear off calendar"))
        add(e("📌", EmojiCategory.OBJECTS, "图钉 置顶 固定 标记 pushpin pin"))
        add(e("📍", EmojiCategory.OBJECTS, "定位 位置 坐标 location pin map"))
        add(e("📎", EmojiCategory.OBJECTS, "回形针 附件 paperclip attach"))
        add(e("🔗", EmojiCategory.OBJECTS, "链接 网址 关联 link url chain"))
        add(e("📏", EmojiCategory.OBJECTS, "尺子 测量 ruler"))
        add(e("✂️", EmojiCategory.OBJECTS, "剪刀 剪切 裁剪 scissors cut"))
        add(e("🗑️", EmojiCategory.OBJECTS, "垃圾桶 删除 回收站 trash delete bin"))
        add(e("📁", EmojiCategory.OBJECTS, "文件夹 目录 folder"))
        add(e("📂", EmojiCategory.OBJECTS, "打开文件夹 目录 open folder"))
        add(e("🗂️", EmojiCategory.OBJECTS, "索引 分类 归档 dividers index"))
        add(e("📖", EmojiCategory.OBJECTS, "书 阅读 看书 学习 open book read study"))
        add(e("📚", EmojiCategory.OBJECTS, "书籍 图书馆 学习 知识 books study library"))
        add(e("📓", EmojiCategory.OBJECTS, "笔记本 日记 notebook"))
        add(e("✏️", EmojiCategory.OBJECTS, "铅笔 编辑 修改 pencil edit write"))
        add(e("🖊️", EmojiCategory.OBJECTS, "钢笔 笔 签名 pen write"))
        add(e("🔍", EmojiCategory.OBJECTS, "搜索 查找 放大镜 search find zoom"))
        add(e("🔎", EmojiCategory.OBJECTS, "放大镜 搜索 查看 search magnifying"))
        add(e("🔔", EmojiCategory.OBJECTS, "铃铛 通知 提醒 订阅 bell notification alert"))
        add(e("🔕", EmojiCategory.OBJECTS, "静音 勿扰 关闭通知 muted bell silent"))
        add(e("📢", EmojiCategory.OBJECTS, "喇叭 公告 广播 megaphone announce"))
        add(e("📣", EmojiCategory.OBJECTS, "扩音器 通知 cheering megaphone"))
        add(e("🛒", EmojiCategory.OBJECTS, "购物车 买买买 购物 shopping cart buy"))
        add(e("🛍️", EmojiCategory.OBJECTS, "购物袋 逛街 买东西 shopping bags"))
        add(e("👑", EmojiCategory.OBJECTS, "皇冠 王者 贵族 VIP crown king queen"))
        add(e("🎩", EmojiCategory.OBJECTS, "礼帽 魔术 绅士 top hat"))
        add(e("👓", EmojiCategory.OBJECTS, "眼镜 glasses"))
        add(e("🕶️", EmojiCategory.OBJECTS, "墨镜 太阳镜 酷 sunglasses"))
        add(e("💍", EmojiCategory.OBJECTS, "戒指 求婚 结婚 ring wedding"))
        add(e("☂️", EmojiCategory.OBJECTS, "雨伞 下雨 umbrella rain"))
        add(e("🧳", EmojiCategory.OBJECTS, "行李箱 旅行 出差 luggage travel"))
        add(e("🛏️", EmojiCategory.OBJECTS, "床 睡觉 休息 bed sleep"))
        add(e("🛋️", EmojiCategory.OBJECTS, "沙发 休息 客厅 couch sofa"))
        add(e("🚿", EmojiCategory.OBJECTS, "淋浴 洗澡 shower"))
        add(e("🛁", EmojiCategory.OBJECTS, "浴缸 泡澡 bathtub"))

        // ==================== 8. SYMBOLS & FLAGS (~110) ====================
        add(e("❤️", EmojiCategory.SYMBOLS_FLAGS, "心 爱心 红心 爱 喜欢 heart red love like"))
        add(e("🧡", EmojiCategory.SYMBOLS_FLAGS, "橙心 爱心 暖心 orange heart love"))
        add(e("💛", EmojiCategory.SYMBOLS_FLAGS, "黄心 爱心 友谊 yellow heart"))
        add(e("💚", EmojiCategory.SYMBOLS_FLAGS, "绿心 爱心 健康 green heart"))
        add(e("💙", EmojiCategory.SYMBOLS_FLAGS, "蓝心 爱心 信任 blue heart"))
        add(e("💜", EmojiCategory.SYMBOLS_FLAGS, "紫心 爱心 浪漫 purple heart"))
        add(e("🖤", EmojiCategory.SYMBOLS_FLAGS, "黑心 酷 black heart"))
        add(e("🤍", EmojiCategory.SYMBOLS_FLAGS, "白心 纯洁 white heart"))
        add(e("🤎", EmojiCategory.SYMBOLS_FLAGS, "棕心 brown heart"))
        add(e("🩷", EmojiCategory.SYMBOLS_FLAGS, "粉心 粉色 爱心 喜欢 pink heart love"))
        add(e("🩵", EmojiCategory.SYMBOLS_FLAGS, "浅蓝心 爱心 light blue heart"))
        add(e("💔", EmojiCategory.SYMBOLS_FLAGS, "心碎 伤心 失恋 难过 broken heart sad"))
        add(e("❤️‍🔥", EmojiCategory.SYMBOLS_FLAGS, "燃烧的心 热情 爱 heart on fire passion"))
        add(e("❤️‍🩹", EmojiCategory.SYMBOLS_FLAGS, "治愈 疗伤 爱心 mending heart heal"))
        add(e("💕", EmojiCategory.SYMBOLS_FLAGS, "双心 爱心 恋爱 two hearts love"))
        add(e("💞", EmojiCategory.SYMBOLS_FLAGS, "旋转爱心 爱 revolving hearts"))
        add(e("💓", EmojiCategory.SYMBOLS_FLAGS, "心跳 激动 爱 beating heart"))
        add(e("💗", EmojiCategory.SYMBOLS_FLAGS, "成长的心 爱心 growing heart"))
        add(e("💖", EmojiCategory.SYMBOLS_FLAGS, "闪亮爱心 喜欢 sparkling heart love"))
        add(e("💘", EmojiCategory.SYMBOLS_FLAGS, "丘比特 一见钟情 爱 cupid heart arrow"))
        add(e("💝", EmojiCategory.SYMBOLS_FLAGS, "礼物爱心 爱 heart ribbon gift"))
        add(e("💟", EmojiCategory.SYMBOLS_FLAGS, "爱心装饰 heart decoration"))
        add(e("💯", EmojiCategory.SYMBOLS_FLAGS, "满分 100 完美 太棒了 hundred 100 perfect"))
        add(e("💢", EmojiCategory.SYMBOLS_FLAGS, "生气 怒 青筋 anger angry mad"))
        add(e("💥", EmojiCategory.SYMBOLS_FLAGS, "爆炸 撞击 震撼 boom collision explode"))
        add(e("💫", EmojiCategory.SYMBOLS_FLAGS, "眩晕 流星 星星 dizzy star"))
        add(e("💦", EmojiCategory.SYMBOLS_FLAGS, "汗 水滴 努力 sweat droplets"))
        add(e("💨", EmojiCategory.SYMBOLS_FLAGS, "快 跑 溜了 吹风 dash wind fast run"))
        add(e("💬", EmojiCategory.SYMBOLS_FLAGS, "对话 聊天 评论 气泡 speech balloon chat comment"))
        add(e("💭", EmojiCategory.SYMBOLS_FLAGS, "思考 想法 气泡 thought balloon think"))
        add(e("💤", EmojiCategory.SYMBOLS_FLAGS, "睡觉 困 晚安 zzz sleep tired"))
        add(e("✅", EmojiCategory.SYMBOLS_FLAGS, "完成 对勾 确认 通过 check mark done yes ok"))
        add(e("☑️", EmojiCategory.SYMBOLS_FLAGS, "勾选 选择 完成 check box"))
        add(e("✔️", EmojiCategory.SYMBOLS_FLAGS, "对 正确 确认 check yes"))
        add(e("❌", EmojiCategory.SYMBOLS_FLAGS, "错 叉 取消 删除 cross mark no wrong cancel"))
        add(e("❎", EmojiCategory.SYMBOLS_FLAGS, "叉 取消 cross button"))
        add(e("➕", EmojiCategory.SYMBOLS_FLAGS, "加号 添加 plus add"))
        add(e("➖", EmojiCategory.SYMBOLS_FLAGS, "减号 减少 minus subtract"))
        add(e("➗", EmojiCategory.SYMBOLS_FLAGS, "除号 divide"))
        add(e("✖️", EmojiCategory.SYMBOLS_FLAGS, "乘号 multiply"))
        add(e("♾️", EmojiCategory.SYMBOLS_FLAGS, "无限 无穷 永远 infinity forever"))
        add(e("‼️", EmojiCategory.SYMBOLS_FLAGS, "双感叹号 重要 紧急 double exclamation"))
        add(e("⁉️", EmojiCategory.SYMBOLS_FLAGS, "惊讶 疑问 感叹问号 exclamation question"))
        add(e("❓", EmojiCategory.SYMBOLS_FLAGS, "问号 疑问 什么 question mark what"))
        add(e("❔", EmojiCategory.SYMBOLS_FLAGS, "白问号 疑问 white question"))
        add(e("❗", EmojiCategory.SYMBOLS_FLAGS, "感叹号 重要 注意 exclamation alert important"))
        add(e("❕", EmojiCategory.SYMBOLS_FLAGS, "白感叹号 exclamation"))
        add(e("⚠️", EmojiCategory.SYMBOLS_FLAGS, "警告 注意 危险 warning caution alert"))
        add(e("🚫", EmojiCategory.SYMBOLS_FLAGS, "禁止 不允许 prohibited forbidden no"))
        add(e("⛔", EmojiCategory.SYMBOLS_FLAGS, "禁止通行 停 no entry stop"))
        add(e("🔞", EmojiCategory.SYMBOLS_FLAGS, "18禁 未成年禁止 no one under 18"))
        add(e("♻️", EmojiCategory.SYMBOLS_FLAGS, "回收 环保 循环 recycle eco"))
        add(e("🔄", EmojiCategory.SYMBOLS_FLAGS, "刷新 同步 循环 refresh sync reload"))
        add(e("🔁", EmojiCategory.SYMBOLS_FLAGS, "循环 重复 repeat loop"))
        add(e("🔀", EmojiCategory.SYMBOLS_FLAGS, "随机 播放 shuffle"))
        add(e("▶️", EmojiCategory.SYMBOLS_FLAGS, "播放 开始 play start"))
        add(e("⏸️", EmojiCategory.SYMBOLS_FLAGS, "暂停 pause"))
        add(e("⏹️", EmojiCategory.SYMBOLS_FLAGS, "停止 stop"))
        add(e("⏭️", EmojiCategory.SYMBOLS_FLAGS, "下一首 下一个 next"))
        add(e("⏮️", EmojiCategory.SYMBOLS_FLAGS, "上一首 上一个 previous"))
        add(e("🔊", EmojiCategory.SYMBOLS_FLAGS, "音量 声音 大声 speaker loud sound"))
        add(e("🔇", EmojiCategory.SYMBOLS_FLAGS, "静音 关闭声音 mute silent"))
        add(e("⬆️", EmojiCategory.SYMBOLS_FLAGS, "上 向上 箭头 up arrow"))
        add(e("⬇️", EmojiCategory.SYMBOLS_FLAGS, "下 向下 箭头 down arrow"))
        add(e("⬅️", EmojiCategory.SYMBOLS_FLAGS, "左 向左 箭头 left arrow"))
        add(e("➡️", EmojiCategory.SYMBOLS_FLAGS, "右 向右 箭头 right arrow"))
        add(e("↗️", EmojiCategory.SYMBOLS_FLAGS, "右上 上升 箭头 up right arrow"))
        add(e("↘️", EmojiCategory.SYMBOLS_FLAGS, "右下 箭头 down right arrow"))
        add(e("↩️", EmojiCategory.SYMBOLS_FLAGS, "返回 撤销 回车 return back undo"))
        add(e("ℹ️", EmojiCategory.SYMBOLS_FLAGS, "信息 详情 说明 info information"))
        add(e("🆕", EmojiCategory.SYMBOLS_FLAGS, "新 最新 新品 new"))
        add(e("🆓", EmojiCategory.SYMBOLS_FLAGS, "免费 free"))
        add(e("🆙", EmojiCategory.SYMBOLS_FLAGS, "升级 顶 向上 up"))
        add(e("🆗", EmojiCategory.SYMBOLS_FLAGS, "好的 OK 可以 ok"))
        add(e("🆒", EmojiCategory.SYMBOLS_FLAGS, "酷 棒 cool"))
        add(e("🆘", EmojiCategory.SYMBOLS_FLAGS, "求救 救命 紧急 sos help"))
        add(e("🔴", EmojiCategory.SYMBOLS_FLAGS, "红点 红色 圆 red circle"))
        add(e("🟠", EmojiCategory.SYMBOLS_FLAGS, "橙点 橙色 圆 orange circle"))
        add(e("🟡", EmojiCategory.SYMBOLS_FLAGS, "黄点 黄色 圆 yellow circle"))
        add(e("🟢", EmojiCategory.SYMBOLS_FLAGS, "绿点 绿色 在线 green circle online"))
        add(e("🔵", EmojiCategory.SYMBOLS_FLAGS, "蓝点 蓝色 圆 blue circle"))
        add(e("🟣", EmojiCategory.SYMBOLS_FLAGS, "紫点 紫色 圆 purple circle"))
        add(e("⚫", EmojiCategory.SYMBOLS_FLAGS, "黑点 黑色 圆 black circle"))
        add(e("⚪", EmojiCategory.SYMBOLS_FLAGS, "白点 白色 圆 white circle"))
        add(e("🔶", EmojiCategory.SYMBOLS_FLAGS, "橙菱形 标记 orange diamond"))
        add(e("🔷", EmojiCategory.SYMBOLS_FLAGS, "蓝菱形 标记 blue diamond"))
        add(e("©️", EmojiCategory.SYMBOLS_FLAGS, "版权 copyright"))
        add(e("®️", EmojiCategory.SYMBOLS_FLAGS, "注册商标 registered"))
        add(e("™️", EmojiCategory.SYMBOLS_FLAGS, "商标 trademark"))
        add(e("🏳️", EmojiCategory.SYMBOLS_FLAGS, "白旗 投降 white flag"))
        add(e("🏴", EmojiCategory.SYMBOLS_FLAGS, "黑旗 black flag"))
        add(e("🏁", EmojiCategory.SYMBOLS_FLAGS, "终点 格子旗 比赛 checkered flag race finish"))
        add(e("🚩", EmojiCategory.SYMBOLS_FLAGS, "红旗 标记 旗帜 red flag"))
        add(e("🏳️‍🌈", EmojiCategory.SYMBOLS_FLAGS, "彩虹旗 骄傲 rainbow flag pride"))
        add(e("🇨🇳", EmojiCategory.SYMBOLS_FLAGS, "中国 国旗 中华 china cn flag"))
        add(e("🇭🇰", EmojiCategory.SYMBOLS_FLAGS, "香港 中国香港 hong kong hk flag"))
        add(e("🇲🇴", EmojiCategory.SYMBOLS_FLAGS, "澳门 中国澳门 macau mo flag"))
        add(e("🇺🇸", EmojiCategory.SYMBOLS_FLAGS, "美国 国旗 usa us america flag"))
        add(e("🇬🇧", EmojiCategory.SYMBOLS_FLAGS, "英国 国旗 uk britain england flag"))
        add(e("🇯🇵", EmojiCategory.SYMBOLS_FLAGS, "日本 国旗 japan jp flag"))
        add(e("🇰🇷", EmojiCategory.SYMBOLS_FLAGS, "韩国 国旗 korea kr flag"))
        add(e("🇫🇷", EmojiCategory.SYMBOLS_FLAGS, "法国 国旗 france fr flag"))
        add(e("🇩🇪", EmojiCategory.SYMBOLS_FLAGS, "德国 国旗 germany de flag"))
        add(e("🇨🇦", EmojiCategory.SYMBOLS_FLAGS, "加拿大 国旗 canada ca flag"))
        add(e("🇦🇺", EmojiCategory.SYMBOLS_FLAGS, "澳大利亚 澳洲 国旗 australia au flag"))
        add(e("🇸🇬", EmojiCategory.SYMBOLS_FLAGS, "新加坡 国旗 singapore sg flag"))
        add(e("🇮🇹", EmojiCategory.SYMBOLS_FLAGS, "意大利 国旗 italy it flag"))
        add(e("🇪🇸", EmojiCategory.SYMBOLS_FLAGS, "西班牙 国旗 spain es flag"))
        add(e("🇷🇺", EmojiCategory.SYMBOLS_FLAGS, "俄罗斯 国旗 russia ru flag"))
        add(e("🇧🇷", EmojiCategory.SYMBOLS_FLAGS, "巴西 国旗 brazil br flag"))
        add(e("🇮🇳", EmojiCategory.SYMBOLS_FLAGS, "印度 国旗 india in flag"))
        add(e("🇪🇺", EmojiCategory.SYMBOLS_FLAGS, "欧盟 欧洲 eu europe flag"))
    }

    // Zero-dependency Hanzi -> Pinyin reading table covering 100% of Chinese characters in EmojiCatalog
    // (including polyphones like 乐=le/yue, 觉=jiao/jue, 行=xing/hang, 长=chang/zhang, 重=zhong/chong, ü->v/u).
    private const val HANZI_PINYIN_PACKED: String =
        "一:yi;丁:ding;万:wan;三:san;上:shang;下:xia;不:bu;丑:chou;世:shi;丘:qiu;业:ye;东:dong;丧:sang;个:ge;中:zhong;串:chuan;" +
        "主:zhu;丽:li;举:ju;么:me;乌:wu;乐:le/yue;乒:ping;乓:pang;乖:guai;乘:cheng;习:xi;书:shu;买:mai;了:le;二:er;云:yun;" +
        "五:wu;亚:ya;亡:wang;交:jiao;京:jing;亮:liang;亲:qin;人:ren;什:shen;介:jie;仓:cang;仔:zi/zai;他:ta;仙:xian;代:dai;以:yi;" +
        "件:jian;任:ren;企:qi;休:xiu;会:hui;伞:san;伤:shang;伪:wei;伽:jia/ga;位:wei;低:di;住:zhu;体:ti;作:zuo;你:ni;使:shi;" +
        "侣:lv/lu;侦:zhen;便:bian/pian;俄:e;保:bao;信:xin;修:xiu;倒:dao;假:jia;做:zuo;停:ting;健:jian;偷:tou;储:chu;傲:ao;像:xiang;" +
        "僵:jiang;儿:er;允:yun;元:yuan;充:chong;先:xian;光:guang;克:ke;免:mian;兔:tu;入:ru;全:quan;八:ba;公:gong;兰:lan;关:guan;" +
        "兴:xing;具:ju;典:dian;兽:shou;册:ce;再:zai;冒:mao;写:xie;军:jun;农:nong;冠:guan;冥:ming;冬:dong;冰:bing;冲:chong;决:jue;" +
        "冷:leng;冻:dong;准:zhun;凋:diao;凌:ling;减:jian;凤:feng;出:chu;击:ji;刀:dao;分:fen;切:qie;列:lie;创:chuang;删:shan;刨:bao/pao;" +
        "利:li;到:dao;刷:shua;刺:ci;剁:duo;剑:jian;剧:ju;剪:jian;力:li;办:ban;加:jia;务:wu;动:dong;努:nu;劳:lao;势:shi;" +
        "勉:mian;勋:xun;勤:qin;勾:gou;勿:wu;包:bao;化:hua;北:bei;匙:shi/chi;医:yi;升:sheng;午:wu;华:hua;单:dan/shan;卖:mai;南:nan;" +
        "博:bo;卜:bu;卡:ka;卫:wei;印:yin;危:wei;卷:juan;厅:ting;历:li;厉:li;压:ya;厘:li;厨:chu;叉:cha;友:you;双:shuang;" +
        "发:fa;取:qu;受:shou;口:kou;古:gu;叫:jiao;叭:ba;可:ke;台:tai;右:you;叶:ye;号:hao;司:si;叹:tan;吃:chi;合:he;" +
        "吉:ji;同:tong;名:ming;吐:tu;向:xiang;吓:xia/he;吧:ba;听:ting;吸:xi;吹:chui;吻:wen;呆:dai;告:gao;呕:ou;员:yuan;味:wei;" +
        "呵:he;呼:hu;命:ming;和:he;咖:ka/ga;咪:mi;品:pin;哇:wa;哈:ha;响:xiang;哒:da;哥:ge;哭:ku;哼:heng;唇:chun;唱:chang;" +
        "商:shang;啡:fei;啤:pi;善:shan;喇:la;喜:xi;喝:he;喱:li;喵:miao;喷:pen;嗨:hai;嘘:xu;嘴:zui;嘻:xi;器:qi;嚏:ti;" +
        "囊:nang;四:si;回:hui;因:yin;团:tuan;园:yuan;困:kun;围:wei;固:gu;国:guo;图:tu;圆:yuan;圈:quan;土:tu;圣:sheng;在:zai;" +
        "地:di;场:chang;圾:ji;址:zhi;坏:huai;坐:zuo;块:kuai;坚:jian;坡:po;垃:la;垒:lei;城:cheng;培:pei;基:ji;堡:bao;塔:ta;" +
        "增:zeng;墨:mo;士:shi;壮:zhuang;声:sheng;壶:hu;备:bei;复:fu;夏:xia;夕:xi;外:wai;多:duo;夜:ye;大:da;天:tian;太:tai;" +
        "夫:fu;失:shi;头:tou;夹:jia;奇:qi/ji;奈:nai;奏:zou;奖:jiang;女:nv/nu;奶:nai;奸:jian;好:hao;妇:fu;妖:yao;妹:mei;始:shi;" +
        "姐:jie;委:wei;威:wei;娇:jiao;婚:hun;婴:ying;嫌:xian;嫩:nen;子:zi;孔:kong;字:zi;存:cun;孤:gu;学:xue;孩:hai;宇:yu;" +
        "安:an;完:wan;宙:zhou;定:ding;宝:bao;实:shi;客:ke;害:hai;宵:xiao;家:jia;宾:bin;宿:su;寄:ji;密:mi;富:fu;察:cha;" +
        "对:dui;导:dao;寿:shou;封:feng;射:she;将:jiang;小:xiao;少:shao;尔:er;尖:jian;尬:ga;尴:gan;尺:chi;尾:wei;居:ju;屈:qu;" +
        "屎:shi;屏:ping;屑:xie;山:shan;岁:sui;岛:dao;崇:chong;崩:beng;工:gong;左:zuo;巧:qiao;巫:wu;差:cha/chai;巴:ba;币:bi;市:shi;" +
        "布:bu;帅:shuai;帆:fan;师:shi;帐:zhang;帜:zhi;带:dai;帽:mao;幕:mu;干:gan;平:ping;年:nian;幸:xing;幻:huan;幽:you;广:guang;" +
        "庆:qing;床:chuang;序:xu;店:dian;度:du;座:zuo;庭:ting;康:kang;建:jian;开:kai;异:yi;弃:qi;式:shi;弓:gong;引:yin;张:zhang;" +
        "弹:tan/dan;强:qiang;归:gui;当:dang;录:lu;形:xing;彩:cai;影:ying;待:dai;律:lv/lu;得:de/dei;御:yu;循:xun;微:wei;德:de;心:xin;" +
        "忌:ji;忍:ren;忘:wang;忧:you;快:kuai;怀:huai;怒:nu;怕:pa;怜:lian;思:si;急:ji;怪:guai;恋:lian;恐:kong;恭:gong;息:xi;" +
        "恶:e;情:qing;惊:jing;惑:huo;惧:ju;惫:bei;想:xiang;愈:yu;意:yi;感:gan;愤:fen;慢:man;慰:wei;憋:bie;懂:dong;懵:meng;" +
        "戏:xi;成:cheng;我:wo;戒:jie;战:zhan;户:hu;房:fang;手:shou;扑:pu;打:da;托:tuo;扩:kuo;扰:rao;扳:ban;扶:fu;找:zhao;" +
        "技:ji;投:tou;护:hu;披:pi;抱:bao;抹:mo;担:dan;拉:la;拍:pai;拒:ju;拜:bai;拥:yong;择:ze;拳:quan;拼:pin;拿:na;" +
        "持:chi;指:zhi;挑:tiao;挞:ta;挥:hui;捂:wu;捏:nie;捧:peng;据:ju;授:shou;掌:zhang;排:pai;探:tan;接:jie;提:ti;插:cha;" +
        "握:wo;搜:sou;搞:gao;摄:she;摇:yao;摊:tan;摩:mo;摸:mo;撒:sa;撞:zhuang;撤:che;播:bo;撼:han;收:shou;改:gai;放:fang;" +
        "救:jiu;教:jiao;散:san;敬:jing;数:shu/shuo;敲:qiao;文:wen;斑:ban;斗:dou;料:liao;斯:si;新:xin;方:fang;施:shi;旅:lv/lu;旋:xuan;" +
        "族:zu;旗:qi;无:wu;日:ri;早:zao;时:shi;明:ming;昏:hun;星:xing;春:chun;显:xian;晕:yun;晚:wan;晨:chen;景:jing;晴:qing;" +
        "智:zhi;暂:zan;暖:nuan;暴:bao;曲:qu;最:zui;月:yue;朋:peng;服:fu;望:wang;期:qi;未:wei;本:ben;术:shu;朵:duo;机:ji;" +
        "权:quan;杆:gan;李:li;束:shu;条:tiao;来:lai;杯:bei;松:song;板:ban;极:ji;果:guo;枫:feng;枯:ku;架:jia;柄:bing;柔:rou;" +
        "柠:ning;查:cha;柴:chai;柱:zhu;柿:shi;标:biao;树:shu;校:xiao;根:gen;格:ge;桃:tao;桌:zhuo;档:dang;桥:qiao;桶:tong;梦:meng;梨:li;" +
        "械:xie;检:jian;棋:qi;棍:gun;棒:bang;棕:zong;植:zhi;椒:jiao;椰:ye;楼:lou;榄:lan;榈:lv/lu;槟:bing/bin;樱:ying;橄:gan;橘:ju;" +
        "橙:cheng;檬:meng;欠:qian;欢:huan;欧:ou;歉:qian;歌:ge;止:zhi;正:zheng;步:bu;武:wu;死:si;毒:du;比:bi;毕:bi;毛:mao;" +
        "民:min;气:qi;水:shui;永:yong;汁:zhi;求:qiu;汉:han;汗:han;池:chi;汤:tang;汪:wang;汽:qi;沉:chen;沙:sha;没:mei;沮:ju;" +
        "河:he;油:you;治:zhi;泉:quan;法:fa;泡:pao;注:zhu;泪:lei;泰:tai;泳:yong;洁:jie;洋:yang;洗:xi;洞:dong;洲:zhou;活:huo;" +
        "派:pai;流:liu;浅:qian;测:ce;浪:lang;浴:yu;海:hai;消:xiao;涕:ti;涨:zhang;淇:qi;淋:lin;淡:dan;添:tian;清:qing;温:wen;" +
        "港:gang;游:you;溃:kui;源:yuan;溜:liu;滑:hua;滚:gun;满:man;滩:tan;滴:di;漏:lou;演:yan;漠:mo;漫:man;澡:zao;澳:ao;" +
        "激:ji;火:huo;灯:deng;灰:hui;灵:ling;炖:dun;炮:pao;炸:zha;点:dian;烈:lie;烛:zhu;烟:yan;烤:kao;烧:shao;烫:tang;热:re;" +
        "焦:jiao;然:ran;煎:jian;照:zhao;煮:zhu;熊:xiong;燃:ran;爆:bao;爪:zhua/zhao;爬:pa;爱:ai;爵:jue;爷:ye;爽:shuang;片:pian;版:ban;" +
        "牌:pai;牙:ya;牛:niu;物:wu;特:te;犬:quan;状:zhuang;犹:you;狂:kuang;狐:hu;狗:gou;独:du;狮:shi;狸:li;狼:lang;猕:mi;" +
        "猪:zhu;猫:mao;猴:hou;玉:yu;王:wang;玫:mei;环:huan;珍:zhen;珠:zhu;班:ban;球:qiu;琴:qin;瑜:yu;瑰:gui;瓜:gua;瓢:piao;" +
        "瓦:wa;甜:tian;生:sheng;用:yong;由:you;甲:jia;电:dian;男:nan;画:hua;界:jie;番:fan;疑:yi;疗:liao;疫:yi;疯:feng;疲:pi;" +
        "疼:teng;病:bing;痛:tong;痴:chi;癫:dian;登:deng;白:bai;的:de/di;皇:huang;皮:pi;益:yi;盐:yan;盒:he;盘:pan;盟:meng;目:mu;" +
        "直:zhi;相:xiang;盾:dun;眉:mei;看:kan;眨:zha;眩:xuan;眯:mi;眼:yan;着:zhe/zhao;睛:jing;睡:shui;瞌:ke;知:zhi;石:shi;码:ma;" +
        "研:yan;硬:ying;确:que;碎:sui;碗:wan;碟:die;碰:peng;磁:ci;示:shi;礼:li;社:she;祈:qi;祝:zhu;神:shen;票:piao;祷:dao;" +
        "禁:jin;福:fu;私:si;秋:qiu;科:ke;秒:miao;租:zu;移:yi;程:cheng;稽:ji;穷:qiong;站:zhan;竞:jing;章:zhang;童:tong;笑:xiao;" +
        "笔:bi;符:fu;第:di;笼:long;等:deng;筋:jin;筑:zhu;筒:tong;筷:kuai;签:qian;管:guan;箭:jian;箱:xiang;篮:lan;篷:peng;籍:ji;" +
        "米:mi;类:lei;粉:fen;粗:cu;粥:zhou;精:jing;糊:hu;糕:gao;糖:tang;糟:zao;系:xi/ji;素:su;索:suo;紧:jin;紫:zi;累:lei;" +
        "纠:jiu;红:hong;约:yue;级:ji;纯:chun;纸:zhi;纽:niu;线:xian;组:zu;绅:shen;终:zhong;绍:shao;结:jie;绝:jue;统:tong;维:wei;" +
        "绵:mian;绷:beng;综:zong;绿:lv/lu;编:bian;缸:gang;网:wang;罗:luo;罩:zhao;置:zhi;羊:yang;美:mei;羞:xiu;群:qun;羽:yu;翻:fan;" +
        "老:lao;考:kao;者:zhe;耐:nai;耳:er;耶:ye;聊:liao;联:lian;聚:ju;聪:cong;肉:rou;肌:ji;肯:ken;育:yu;背:bei;胜:sheng;" +
        "胡:hu;胶:jiao;能:neng;脂:zhi;脑:nao;脚:jiao;脸:lian;腿:tui;臂:bi;自:zi;致:zhi;舌:she;舒:shu;舔:tian;舞:wu;航:hang;" +
        "船:chuan;良:liang;色:se;艳:yan;艺:yi;节:jie;芒:mang;芙:fu;芝:zhi;花:hua;芽:ya;苗:miao;苦:ku;英:ying;苹:ping;茄:qie/jia;" +
        "茫:mang;茶:cha;草:cao;荣:rong;药:yao;荷:he;莓:mei;菊:ju;菜:cai;菠:bo;菱:ling;萄:tao;萌:meng;萎:wei;萝:luo;营:ying;" +
        "萨:sa;落:luo/la;葡:pu;葵:kui;蓉:rong;蓝:lan;蔬:shu;蕉:jiao;薯:shu;藏:cang/zang;虎:hu;虑:lv/lu;虫:chong;虹:hong;虾:xia;蚁:yi;" +
        "蚂:ma;蚊:wen;蛇:she;蛋:dan;蛙:wa;蛛:zhu;蜂:feng;蜗:wo;蜘:zhi;蜜:mi;蜡:la;蜥:xi;蜴:yi;蝙:bian;蝠:fu;蝴:hu;" +
        "蝶:die;螃:pang;融:rong;蟹:xie;行:xing/hang;街:jie;表:biao;袋:dai;裁:cai;裂:lie;装:zhuang;裹:guo;西:xi;要:yao;见:jian;观:guan;" +
        "视:shi;觉:jiao/jue;角:jiao/jue;解:jie;言:yan;誉:yu;警:jing;计:ji;订:ding;认:ren;记:ji;讶:ya;许:xu;论:lun;设:she;评:ping;" +
        "识:shi;诊:zhen;试:shi;话:hua;诞:dan;详:xiang;语:yu;说:shuo;读:du;调:tiao/diao;谊:yi;谎:huang;谢:xie;谱:pu;豆:dou;豚:tun;" +
        "象:xiang;豫:yu;豹:bao;贝:bei;财:cai;货:huo;购:gou;贴:tie;贵:gui;费:fei;赛:sai;赞:zan;走:zou;起:qi;超:chao;越:yue;" +
        "趋:qu;足:zu;跆:tai;跌:die;跑:pao;跨:kua;路:lu;跳:tiao;踢:ti;踩:cai;蹈:dao;身:shen;躬:gong;车:che;轨:gui;转:zhuan;" +
        "轮:lun;软:ruan;轻:qing;轿:jiao;辈:bei;辑:ji;输:shu;辣:la;边:bian;达:da;过:guo;运:yun;近:jin;返:fan;远:yuan;迪:di;" +
        "迷:mi;迹:ji;选:xuan;透:tou;递:di;通:tong;逛:guang;速:su;逼:bi;道:dao;邮:you;郁:yu;郎:lang;都:dou/du;鄙:bi;配:pei;" +
        "酒:jiu;酪:lao;酷:ku;酸:suan;醉:zui;醒:xing;释:shi;重:zhong/chong;野:ye;量:liang;金:jin;针:zhen;钉:ding;钓:diao;钞:chao;钟:zhong;" +
        "钢:gang;钥:yao;钱:qian;钻:zuan;铁:tie;铃:ling;铅:qian;铛:dang;铜:tong;银:yin;链:lian;销:xiao;锁:suo;锅:guo;错:cuo;锚:mao;" +
        "锤:chui;键:jian;镑:bang;镜:jing;长:chang/zhang;门:men;闪:shan;闭:bi;问:wen;间:jian;闸:zha;闹:nao;闻:wen;阅:yue;队:dui;防:fang;" +
        "阳:yang;阴:yin;附:fu;际:ji;降:jiang/xiang;限:xian;院:yuan;除:chu;险:xian;随:sui;隐:yin;难:nan;雀:que;雄:xiong;雏:chu;雨:yu;" +
        "雪:xue;雷:lei;雾:wu;震:zhen;霞:xia;露:lu/lou;霸:ba;青:qing;静:jing;非:fei;面:mian;靶:ba;鞠:ju;鞭:bian;韩:han;音:yin;" +
        "页:ye;顶:ding;颂:song;颈:jing;频:pin;题:ti;额:e;风:feng;飞:fei;食:shi;餐:can;饭:fan;饮:yin;饰:shi;饺:jiao;饼:bing;" +
        "馆:guan;馋:chan;首:shou;香:xiang;马:ma;驼:tuo;骂:ma;骄:jiao;骆:luo;验:yan;骑:qi;骗:pian;骨:gu;骰:tou;骷:ku;髅:lou;" +
        "高:gao;鬼:gui;魔:mo;鱼:yu;鱿:you;鲜:xian;鲨:sha;鲸:jing;鳄:e;鸟:niao;鸡:ji;鸭:ya;鸽:ge;鹅:e;鹉:wu;鹦:ying;" +
        "鹰:ying;鹿:lu;麋:mi;麦:mai;麻:ma;黄:huang;黑:hei;默:mo;鼓:gu;鼠:shu;鼻:bi;齿:chi;龄:ling;龇:zi;龙:long;龟:gui"

    private val hanziPinyinMap: Map<Char, List<String>> by lazy {
        val map = HashMap<Char, List<String>>(2048)
        for (entry in HANZI_PINYIN_PACKED.split(';')) {
            if (entry.length < 3 || entry[1] != ':') continue
            val ch = entry[0]
            val syls = entry.substring(2).split('/').filter { it.isNotEmpty() }
            if (syls.isNotEmpty()) {
                map[ch] = syls
            }
        }
        map
    }

    private fun expandTokenPinyin(token: String): Pair<List<String>, List<String>> {
        var hanziCount = 0
        for (ch in token) {
            if (ch in '\u4E00'..'\u9FFF') hanziCount++
        }
        if (hanziCount == 0) return emptyList<String>() to emptyList()

        var combos: List<Pair<String, String>> = listOf("" to "")
        for (ch in token) {
            if (ch in '\u4E00'..'\u9FFF') {
                val syls = hanziPinyinMap[ch] ?: continue
                val next = ArrayList<Pair<String, String>>(minOf(6, combos.size * syls.size))
                for ((fullPrefix, initPrefix) in combos) {
                    for (syl in syls) {
                        if (next.size < 6) {
                            next.add((fullPrefix + syl) to (initPrefix + syl[0]))
                        }
                    }
                }
                if (next.isNotEmpty()) {
                    combos = next
                }
            } else if (ch.isLetterOrDigit()) {
                combos = combos.map { (f, i) -> (f + ch) to (i + ch) }
            }
        }

        val fullList = combos.map { it.first }.filter { it.isNotEmpty() }.distinct()
        val initList = if (token.length >= 2) {
            combos.map { it.second }.filter { it.length >= 2 }.distinct()
        } else {
            emptyList()
        }
        return fullList to initList
    }

    private data class IndexedEmoji(
        val entry: EmojiEntry,
        val lowerKeywords: String,
        val tokens: List<String>,
        val pinyinFullTokens: List<Pair<String, Int>>,
        val pinyinInitialTokens: List<Pair<String, Int>>
    )

    private val indexedEntries: List<IndexedEmoji> by lazy {
        allEntries.map { entry ->
            val lower = entry.keywords.lowercase(Locale.ROOT)
            val tokens = lower.split(' ').filter { it.isNotEmpty() }
            val pyFull = ArrayList<Pair<String, Int>>(tokens.size)
            val pyInit = ArrayList<Pair<String, Int>>(tokens.size)
            for ((tIdx, tok) in tokens.withIndex()) {
                val (fullVariants, initVariants) = expandTokenPinyin(tok)
                for (fv in fullVariants) {
                    pyFull.add(fv to tIdx)
                }
                for (iv in initVariants) {
                    pyInit.add(iv to tIdx)
                }
            }
            IndexedEmoji(entry, lower, tokens, pyFull, pyInit)
        }
    }

    private val categoryMap: Map<EmojiCategory, List<EmojiEntry>> by lazy {
        allEntries.groupBy { it.category }
    }

    fun byCategory(category: EmojiCategory): List<EmojiEntry> {
        if (category == EmojiCategory.RECENT) return emptyList()
        return categoryMap[category].orEmpty()
    }

    /**
     * Instant bilingual Chinese + English + Mandarin Pinyin / Initialism emoji search
     * supporting multi-token, exact-token, prefix, Pinyin (`kaixin`, `xiao`, `mao`),
     * and Pinyin initialisms (`kx`, `gx`, `dx`, `sq`).
     */
    fun search(query: String, limit: Int = 80): List<EmojiEntry> {
        val trimmed = query.trim().lowercase(Locale.ROOT)
        if (trimmed.isEmpty() || limit <= 0) return emptyList()

        val queryTokens = trimmed.split(' ').filter { it.isNotEmpty() }
        val scored = ArrayList<Pair<EmojiEntry, Int>>(32)

        for (item in indexedEntries) {
            if (item.entry.emoji == trimmed) {
                scored.add(item.entry to 1000)
                continue
            }

            var totalScore = 0
            var allMatched = true
            for (qt in queryTokens) {
                var tokenScore = 0
                for ((tIdx, tok) in item.tokens.withIndex()) {
                    val posBonus = (12 - tIdx).coerceAtLeast(0)
                    when {
                        tok == qt -> {
                            tokenScore = maxOf(tokenScore, 100 + posBonus)
                        }
                        tok.startsWith(qt) -> {
                            tokenScore = maxOf(tokenScore, 65 + posBonus)
                        }
                        tok.contains(qt) -> {
                            tokenScore = maxOf(tokenScore, 35 + posBonus)
                        }
                    }
                }

                val cleanQt = qt.replace("'", "")
                if (cleanQt.isNotEmpty() && cleanQt.all { it in 'a'..'z' || it in '0'..'9' }) {
                    for ((pyTok, tIdx) in item.pinyinFullTokens) {
                        val posBonus = (12 - tIdx).coerceAtLeast(0)
                        when {
                            pyTok == cleanQt -> {
                                tokenScore = maxOf(tokenScore, 96 + posBonus)
                            }
                            cleanQt.length >= 2 && pyTok.startsWith(cleanQt) -> {
                                tokenScore = maxOf(tokenScore, 62 + posBonus)
                            }
                            cleanQt.length >= 2 && pyTok.contains(cleanQt) -> {
                                tokenScore = maxOf(tokenScore, 34 + posBonus)
                            }
                        }
                    }
                    if (cleanQt.length >= 2) {
                        for ((initTok, tIdx) in item.pinyinInitialTokens) {
                            val posBonus = (12 - tIdx).coerceAtLeast(0)
                            when {
                                initTok == cleanQt -> {
                                    tokenScore = maxOf(tokenScore, 88 + posBonus)
                                }
                                cleanQt.length >= 3 && initTok.startsWith(cleanQt) -> {
                                    tokenScore = maxOf(tokenScore, 58 + posBonus)
                                }
                            }
                        }
                    }
                }

                if (tokenScore == 0 && item.lowerKeywords.contains(qt)) {
                    tokenScore = 25
                }
                if (tokenScore == 0) {
                    allMatched = false
                    break
                }
                totalScore += tokenScore
            }

            if (allMatched && totalScore > 0) {
                scored.add(item.entry to totalScore)
            }
        }

        if (scored.isEmpty()) return emptyList()
        scored.sortByDescending { it.second }
        return scored.take(limit).map { it.first }
    }

    fun findEntry(emoji: String): EmojiEntry? {
        return allEntries.firstOrNull { it.emoji == emoji }
    }
}
