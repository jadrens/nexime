#!/usr/bin/env python3
"""Zero-Shot Base Model Associativity ('真·联想度') Benchmark for NexIME.

Evaluates raw Pretrained/Base Causal LMs strictly on **IME Associativity** — ZERO multiple-choice
exam questions (no C-Eval / CMMLU / MMLU / GSM8K):
  1. Contextual Next-Word / Phrase Ranking (60 6-way everyday prefixes across 6 categories:
     daily chat, natural collocations, workplace, tech/medical, modern vernacular, smart punctuation)
  2. Open-Ended Top-5 Next-Phrase Generation Hit Rate & Exam-Contamination Rate (40 prefixes)
  3. Contextual Homophone / Near-Homophone Disambiguation Accuracy (50 real minimal sets)
  4. Tokenizer-Agnostic Bits-Per-Character (BPC) on 50 natural multi-sentence Chinese passages
  5. Forward-Pass & 5-Beam Continuation Latency (ms) + Estimated Q4_K_M GGUF Size (MB)
"""

from __future__ import annotations

import argparse
import gc
import json
import math
import time
from typing import Any

import torch
import torch.nn.functional as F
import transformers.utils.import_utils as _tf_import_utils
from transformers import AutoConfig, AutoModelForCausalLM, AutoTokenizer

# Compatibility shim for custom remote_code models (e.g. openbmb/MiniCPM4-0.5B) on transformers >= 5.0
if not hasattr(_tf_import_utils, "is_torch_fx_available"):
    _tf_import_utils.is_torch_fx_available = lambda: True  # type: ignore[attr-defined]
import transformers.modeling_utils as _tf_modeling_utils
if not hasattr(_tf_modeling_utils, "ALL_PARALLEL_STYLES") or _tf_modeling_utils.ALL_PARALLEL_STYLES is None:
    _tf_modeling_utils.ALL_PARALLEL_STYLES = ["colwise", "rowwise", "colwise_rep", "rowwise_rep"]

DEFAULT_MODELS: list[str] = [
    "Qwen/Qwen3-0.6B-Base",
    "Qwen/Qwen3.5-0.8B-Base",
    "openbmb/MiniCPM4-0.5B",
    "tencent/Hunyuan-0.5B-Pretrain",
    "Qwen/Qwen2.5-0.5B",
    "baidu/ERNIE-4.5-0.3B-Base-PT",
]

# ---------------------------------------------------------------------------
# 1. Contextual Next-Word / Phrase Ranking (60 cases = 6 categories x 10)
#    (category, prefix, gold_continuation, [5 plausible distractors])
# ---------------------------------------------------------------------------
NEXT_WORD_CASES: list[tuple[str, str, str, list[str]]] = [
    # (1) Daily WeChat / Spoken Chat (10)
    ("daily_chat", "外面下大雨了，出门记得", "带伞", ["喝汤", "关灯", "洗碗", "叠被", "浇花"]),
    ("daily_chat", "我刚到你们小区大门口，你", "快下来吧", ["早点睡觉", "慢慢洗脸", "明天再看", "注意坐姿", "别忘浇水"]),
    ("daily_chat", "时间不早了，早点休息，", "晚安", ["早安", "你好", "欢迎", "久仰", "借过"]),
    ("daily_chat", "今天中午不想做饭，要不点个", "外卖", ["闹钟", "日历", "窗帘", "书架", "灯泡"]),
    ("daily_chat", "我手机快没电自动关机了，借我一下", "充电宝", ["指甲刀", "体温计", "订书机", "雨刮器", "鼠标垫"]),
    ("daily_chat", "路上有点堵车，我大概还要十", "分钟到", ["公斤重", ["米左右"][0], "块钱买", "层楼高", "本书看"]),
    ("daily_chat", "周末在家闲着也是闲着，不如一起出去", "逛逛", ["背诵", "罚站", "抄写", "点名", "阅卷"]),
    ("daily_chat", "刚才快递小哥打电话，说包裹已经放在", "驿站了", ["锅里了", "树上了", "水里了", "袖口了", "屋顶了"]),
    ("daily_chat", "这双鞋尺码稍微偏小一点，我想换大一", "码", ["斤", "升", "亩", "吨", "秒"]),
    ("daily_chat", "你先忙手头的事，忙完了给我发个", "消息", ["奖状", "传单", "车票", "菜单", "收据"]),

    # (2) Natural Collocations & Idiomatic Continuations (10)
    ("collocation", "这件事牵涉面很广，我们还是得从长", "计议", ["打算", "计算", "会议", "记忆", "建议"]),
    ("collocation", "她处理突发问题向来雷厉", "风行", ["雨下", "云散", "电闪", "雪飘", "雾起"]),
    ("collocation", "咱们都是老熟人了，我就打开天窗说", "亮话", ["大话", "笑话", "假话", "悄悄话", "客套话"]),
    ("collocation", "虽然第一次尝试失败了，但千万不要灰", "心", ["色", "尘", "暗", "白", "烬"]),
    ("collocation", "这两套设计方案各有千秋，实在难分", "伯仲", ["东西", "彼此", "大小", "长短", "远近"]),
    ("collocation", "平时不烧香，临时抱", "佛脚", ["大腿", "枕头", "书本", "电脑", "水杯"]),
    ("collocation", "光喊口号没用，关键是要把措施落到", "实处", ["远处", "高处", "暗处", "别处", "住处"]),
    ("collocation", "你先别急着下结论，事情还没水落", "石出", ["花开", "木断", "云开", "风止", "鱼跃"]),
    ("collocation", "悬着的心终于放下来，总算能松一口", "气了", ["水了", ["饭了"][0], "风了", "茶了", "汤了"]),
    ("collocation", "他闹出的这个乌龙真是让人哭笑", "不得", ["不止", "不休", "不停", "不堪", "不迭"]),

    # (3) Workplace & Collaboration (10)
    ("workplace", "麻烦帮我仔细核对一下这张报表里的", "数据", ["风景", "菜谱", "歌词", "剧本", "天气"]),
    ("workplace", "下午三点的项目评审会改期了，大家收到请", "回复", ["鼓掌", "唱歌", "跑步", "买单", "合影"]),
    ("workplace", "这个版本下周一必须准时上线，排期非常", "紧张", ["宽敞", ["柔软"][0], "清淡", "凉爽", "平坦"]),
    ("workplace", "合同签完字盖好章后，麻烦扫描一份发我", "邮箱", ["衣柜", "冰箱", "抽屉", "阳台", "车库"]),
    ("workplace", "今晚客户端全量发版，值班同学盯紧线上", "监控", ["黑板", "沙盘", "海报", "窗台", "茶水间"]),
    ("workplace", "不好意思刚才在开会没看手机，现在方便", "通电话吗", ["去游泳吗", "买家具吗", "洗衣服吗", "剪头发吗", "种花草吗"]),
    ("workplace", "我把初版方案发到项目群里了，欢迎大家多提", "宝贵意见", ["行李箱包", "节日礼物", "超市购物", "健身器材", "旅游景点"]),
    ("workplace", "本月差旅报销截止到周五下班前，记得把发票贴", "好交上来", ["在窗户上", "在地板上", "进相册里", "到衣领上", "在镜子上"]),
    ("workplace", "这次活动能圆满落地，离不开各个团队的通力", "配合", ["围观", "闲聊", "请假", "路过", "散步"]),
    ("workplace", "需求文档里有个交互细节不太清楚，想跟你当面", "确认一下", ["表扬一下", "庆祝一下", "参观一下", "锻炼一下", "打扫一下"]),

    # (4) Tech / Dev & Everyday Medical (10)
    ("tech_med", "线上接口突然报五百错误，赶紧登录服务器查一下", "日志", ["壁纸", "字体", "音箱", "键盘", "屏保"]),
    ("tech_med", "训练神经网络时如果学习率设得过大，很容易导致梯度", "爆炸", ["结冰", "生锈", "发芽", "褪色", "返潮"]),
    ("tech_med", "服务跑了两天内存占用一路飙升，怀疑存在内存", "泄漏", ["骨折", "脱臼", "感冒", "失眠", "过敏"]),
    ("tech_med", "最近嗓子化脓发烧好几天，去医院门诊先抽血查了个", "血常规", ["视力表", "肺活量", "握力器", "身高尺", "色盲卡"]),
    ("tech_med", "医生交代这盒头孢胶囊每天早晚饭后温水送服一", "粒", ["斤", "桶", "箱", "米", "捆"]),
    ("tech_med", "切换分支拉代码之前，记得先把本地还没提交的修改暂", "存起来", ["扔下楼", "晒干透", "煮沸腾", "叠整齐", "擦干净"]),
    ("tech_med", "这张千万级大表按手机号查询太慢了，需要建一个联合", "索引", ["文件夹", "回收站", "快捷键", "压缩包", "输入法"]),
    ("tech_med", "长辈血压偏高，平时家里做菜一定要注意少盐少", "油", ["水", "米", "碗", "锅", "醋"]),
    ("tech_med", "把前端静态资源部署到边缘节点后，能大幅降低首屏加载", "延迟", ["温度", "湿度", "海拔", "亮度", "音量"]),
    ("tech_med", "上午刚做完核磁共振检查，等下午出报告了再找医生看", "结果", ["风景", "节目", "比赛", "电影", "演出"]),

    # (5) Modern Life & Internet Vernacular (10)
    ("modern_life", "这家新开的网红餐厅太火了，周末去吃起码得排两小时", "队", ["车", "船", "树", "书", "桥"]),
    ("modern_life", "连续通宵赶完两个大项目，感觉整个身体都被掏", "空了", ["满了", "厚了", "宽了", "甜了", "暖了"]),
    ("modern_life", "双十一趁满减囤了一堆纸巾洗衣液，回家拆快递拆到手", "软", ["长", "白", "宽", "亮", "圆"]),
    ("modern_life", "晚上别再熬夜刷短视频了，小心明天早上闹钟响了起不", "来", ["去", "开", "出", "回", "过"]),
    ("modern_life", "本来立志减肥晚上不吃主食，结果半夜没忍住点了一顿", "烧烤", ["牙膏", "洗衣粉", "洗发水", "沐浴露", "护手霜"]),
    ("modern_life", "这部悬疑电影的结局反转太绝了，没看之前千万别看评论区剧", "透", ["烈", "场", "本", "团", "照"]),
    ("modern_life", "刚发下来的工资还没捂热乎，交完房租水电就所剩无", "几了", ["数了", "穷了", "敌了", "踪了", "谓了"]),
    ("modern_life", "这家街边小馆子性价比绝了，不仅菜量大而且味道也没得", "说", ["看", "听", "走", "跑", "坐"]),
    ("modern_life", "车票酒店和攻略全都订好了，就等明天一早拎包出", "发", ["生", "现", "版", "产", "品"]),
    ("modern_life", "每次他说要请客吃饭都是雷声大雨点", "小", ["多", "快", "圆", "白", "高"]),

    # (6) Contextual Smart Punctuation Intuition (10)
    ("smart_punct", "你今天晚上到底回不回来吃饭", "？", ["。", "，", "；", "：", "、"]),
    ("smart_punct", "太棒了我们团队终于拿下一等奖了", "！", ["？", "，", "；", "：", "、"]),
    ("smart_punct", "请问去二号航站楼的摆渡车在哪里坐", "？", ["！", "，", "；", "：", "、"]),
    ("smart_punct", "千万当心脚下台阶路滑", "！", ["？", "，", "；", "：", "、"]),
    ("smart_punct", "材料我已经全部整理好发到你邮箱了", "。", ["？", "、", "：", "；", "（"]),
    ("smart_punct", "你怎么到现在还没出门呀", "？", ["。", "，", "；", "：", "、"]),
    ("smart_punct", "虽然今天外面风有点大", "，", ["？", "！", "。", "；", "、"]),
    ("smart_punct", "祝大家新的一年身体健康万事如意", "！", ["？", "，", "；", "：", "、"]),
    ("smart_punct", "你觉得这两个方案哪个更合适呢", "？", ["！", "，", "；", "：", "、"]),
    ("smart_punct", "这件事说来话长，等见面了我再慢慢跟你说", "。", ["？", "、", "：", "；", "《"]),
]

# ---------------------------------------------------------------------------
# 2. Open-Ended Next-Phrase Generation Prompts (40 prefixes)
#    (prefix, list_of_acceptable_natural_prefixes_in_generated_text)
# ---------------------------------------------------------------------------
OPEN_GEN_CASES: list[tuple[str, list[str]]] = [
    ("外面下大雨了，出门记得", ["带伞", "拿伞", "打伞", "带把伞", "带雨伞", "穿雨衣", "注意安全", "多穿"]),
    ("时间不早了，早点休息，", ["晚安", "明天", "别熬夜", "好梦", "早点睡"]),
    ("我手机快没电了，借我一下", ["充电", "数据线", "手机", "电源"]),
    ("平时不烧香，临时抱", ["佛脚"]),
    ("咱们打开天窗说", ["亮话"]),
    ("这件事没那么简单，我们还得从长", ["计议"]),
    ("他办事向来雷厉", ["风行"]),
    ("水落才能", ["石出"]),
    ("这两个人实力相当，真是难分", ["伯仲", "高下", "胜负", "上下", "轩轾"]),
    ("麻烦帮我核对一下这份表格里的", ["数据", "内容", "信息", "数字", "金额"]),
    ("下午的会议改到明天上午十点，收到请", ["回复", "知悉", "确认", "告知", "扣"]),
    ("线上服务突然报错，快去查一下", ["日志", "原因", "服务器", "监控", "代码", "数据库"]),
    ("训练模型时学习率太大容易导致梯度", ["爆炸", "发散", "不稳定", "消失"]),
    ("这段C++代码忘记释放指针，导致了严重的内存", ["泄漏", "泄露", "溢出"]),
    ("感冒发烧去医院，医生先让我抽血查个", ["血常规", "血", "血象"]),
    ("高血压患者平时饮食要注意少盐少", ["油", "糖", "脂", "吃"]),
    ("这家火锅店太火了，每次去都要排很长的", ["队", "长队"]),
    ("连续加班一周，感觉身体被掏", ["空"]),
    ("看悬疑电影之前千万别看评论区，免得被剧", ["透"]),
    ("刚发完工资交完房租，钱包里就所剩无", ["几"]),
    ("你今天晚上回不回来吃饭", ["？", "呀", "啊", "呢", "吗"]),
    ("请问去火车站怎么走", ["？", "啊", "呀", "最快", "最近"]),
    ("太好了我们终于成功了", ["！", "，", "。"]),
    ("小心前面路滑", ["！", "，"]),
    ("不好意思刚在开会没看到消息，现在", ["方便", "有空", "才看到", "回你", "给你"]),
    ("今天天气真不错，非常适合出去", ["走走", "散步", "逛逛", "玩", "踏青", "晒太阳", "旅游"]),
    ("他这个人嘴上答应得好好的，其实根本没放在", ["心上", "心里", "眼里"]),
    ("千里之行，始于", ["足下"]),
    ("塞翁失马，焉知", ["非福"]),
    ("画龙还需", ["点睛"]),
    ("百闻不如", ["一见"]),
    ("事实胜于", ["雄辩"]),
    ("吃一堑，长一", ["智"]),
    ("如果有什么不清楚的地方，随时跟我", ["联系", "沟通", "说", "发消息", "讲", "确认"]),
    ("为了防止数据丢失，重要文件一定要定期", ["备份", "保存", "归档", "上传"]),
    ("出门在外一定要照顾好", ["自己", "身体"]),
    ("这件衣服穿在你身上真", ["好看", "合适", "合身", "漂亮", "显瘦", "精神"]),
    ("熬夜对身体不好，以后尽量早点", ["睡", "休息", "上床"]),
    ("我已经到餐厅了，你到哪儿", ["了", "啦", "呢"]),
    ("多亏了你的帮忙，不然我真不知道该怎么", ["办", "处理", "解决", "弄", "好"]),
]

EXAM_POLLUTION_MARKERS: tuple[str, ...] = (
    "A.", "B.", "C.", "D.", "A、", "B、", "答案", "解析：", "故选", "【解析】", "【答案】", "判断题", "选择题"
)

# ---------------------------------------------------------------------------
# 3. Contextual Homophone / Same-Length Disambiguation (50 minimal sets)
#    (context_prefix, gold_word, [homophone_distractors])
# ---------------------------------------------------------------------------
HOMOPHONE_CASES: list[tuple[str, str, list[str]]] = [
    ("请大家在阅览室里保持安", "静", ["境", "敬", "净", "径", "镜"]),
    ("这次更新修复了严重的内存泄", "漏", ["露", "陋", "镂", "瘘"]),
    ("他在新成立的部门里担", "任", ["人", "仁", "刃", "韧"]),
    ("我们必须加快工程进", "度", ["渡", "妒", "镀", "肚"]),
    ("出门旅游前要提前准备必", "需品", ["须品", "虚品", "嘘品"]),
    ("抱歉让你久等了，我现", "在", ["再", "载", "宰"]),
    ("明天的汇报材料你准备好了没，别忘了再检查一", "遍", ["便", "变", "辨", "辩"]),
    ("每天坚持锻炼身体，工作效率也会提", "高", ["糕", "膏", "篙", "羔"]),
    ("公司决定下个月正式启", "用", ["永", "涌", "勇", "蛹"]),
    ("这笔报销款已经打到你的银行", "账户", ["胀户", "障户", "仗户", "帐户"]),
    ("他工作多年积累了非常丰富的经", "验", ["厌", "艳", "雁", "焰"]),
    ("遇到紧急情况千万要保持冷", "静", ["境", "敬", "净", "竞"]),
    ("把白糖倒进温水里搅拌一下很快就溶", "解了", ["姐了", "节了", "劫了"]),
    ("报名截止日期是本周五，请大家抓紧时间提", "交", ["骄", "浇", "焦", "胶"]),
    ("广大市民积极向有关部门反", "映情况", ["应情况", "硬情况", "映晴况"]),
    ("宪法赋予公民神圣不可侵犯的权", "利", ["力", "立", "历", "丽"]),
    ("国家机关必须依法行使手中的权", "力", ["利", "立", "历", "例"]),
    ("截至目前，报名人数已经突", "破", ["迫", "魄", "颇", "泼"]),
    ("两位老朋友多年未见，一见面就热情地寒", "暄", ["喧", "宣", "轩", "萱"]),
    ("长期久坐不动容易导致腰背肌肉松", "弛", ["驰", "池", "迟", "持"]),
    ("受了这么大的委", "屈", ["曲", "驱", "躯", "趋"]),
    ("这条山路蜿蜒曲折，开车一定要格外小", "心", ["新", "辛", "薪", "欣"]),
    ("警方正在对这起电信诈骗案全力侦", "办", ["半", "伴", "扮", "绊"]),
    ("新学期开始了，学校对校园安全工作进行了周密部", "署", ["属", "暑", "鼠", "蜀"]),
    ("这篇论文逻辑严密，论据非常充", "分", ["纷", "芬", "吩", "氛"]),
    ("他总是设身处地为别人着", "想", ["响", "享", "饷", "晌"]),
    ("这台老空调噪音太大，晚上吵得人睡不着", "觉", ["叫", "校", "较", "轿"]),
    ("由于天气原因，原定于今晚起飞的航班被迫延", "误", ["务", "物", "雾", "悟"]),
    ("请各位乘客系好安全", "带", ["代", "待", "袋", "贷"]),
    ("这款手机的续航表现非常出", "色", ["涩", "瑟", "塞", "啬"]),
    ("我们要坚决杜绝铺张浪", "费", ["废", "肺", "沸", "吠"]),
    ("经过三天三夜的抢修，受损通信光缆终于恢", "复", ["复", "付", "负", "富"][1:]),
    ("这幅山水画意境深远，令人叹为观", "止", ["指", "纸", "址", "趾"]),
    ("签合同前一定要把每一条违约责任看清", "楚", ["储", "处", "础", "杵"]),
    ("他凭着一股不服输的韧", "劲", ["进", "近", "尽", "禁"]),
    ("雨后山林里的空气格外清", "新", ["心", "辛", "薪", "馨"]),
    ("这家老字号糕点铺每天早上都供不应", "求", ["球", "囚", "裘", "泅"]),
    ("在大家的共同努力下，难题终于迎刃而", "解", ["姐", "节", "劫", "洁"]),
    ("你把文件放在桌子上就行，不用特", "意跑一趟", ["义跑一趟", "异跑一趟", "议跑一趟"]),
    ("这件羊毛衫洗的时候千万不能用开水", "烫", ["趟", "淌", "趟"]),
    ("做实验记录数据时必须实事求", "是", ["事", "式", "势", "室"]),
    ("他的演讲深入浅出，赢得了全场热烈的掌", "声", ["生", "升", "牲", "甥"]),
    ("这药苦得很，喝完赶紧吃颗糖压一", "压", ["押", "鸭", "丫", "鸦"]),
    ("周末去郊外露营，晚上抬头就能看到满天繁", "星", ["兴", "腥", "猩", "惺"]),
    ("麻烦帮我把客厅的空调温度调低两", "度", ["渡", "妒", "镀", "杜"]),
    ("对于客户的合理诉求，我们应当及时予以回", "应", ["映", "硬", "印", "荫"]),
    ("这套开源输入法支持双拼与九宫格自定", "义", ["意", "议", "异", "译"]),
    ("虽然任务艰巨，但大家依然充满信", "心", ["新", "辛", "薪", "欣"]),
    ("雨停之后，天边挂起了一道绚丽的彩", "虹", ["红", "洪", "鸿", "宏"]),
    ("临走之前记得检查一下煤气阀门关好没", "有", ["友", "酉", "莠", "黝"]),
]

# ---------------------------------------------------------------------------
# 4. Natural Chinese Passages for Tokenizer-Agnostic BPC (50 passages)
# ---------------------------------------------------------------------------
NATURAL_CORPUS: list[tuple[str, str]] = [
    ("chat", "今天下班路上突然下起了暴雨，幸好我包里一直备着一把折叠伞，不然全身都要淋透了。到家煮了一碗热腾腾的西红柿鸡蛋面，吃完顿时觉得舒服多了。"),
    ("chat", "你明天早上几点的高铁呀？要不要我提前叫个车送你去车站？周末早高峰那边挺容易堵车的，早点出发心里踏实一点。"),
    ("chat", "刚才我去楼下超市买水果，看到今年第一批赣南脐橙上市了，挑了几个尝了一下特别甜，顺便给你也买了一袋放前台了。"),
    ("chat", "昨晚邻居家里装修钻墙吵到十一点，害得我今天早上困得睁不开眼，到公司连喝了两杯冰美式才缓过神来。"),
    ("chat", "这周末天气预报说是大晴天，温度二十二度不冷不热的，咱们约上老张他们一家去森林公园野餐怎么样？"),
    ("chat", "我刚把手机系统升级到最新版本，续航好像比之前耐用了一点，而且过渡动画也顺滑了不少，你也可以升一下试试。"),
    ("chat", "刚才外卖小哥送错了，把隔壁那家的麻辣香锅送到我门口了，我赶紧追出去喊住他换了回来。"),
    ("chat", "妈，我刚下飞机已经拿到行李了，正在排队坐地铁回家，你们晚饭先吃不用等我，我大概一个小时左右到家。"),
    ("chat", "这家理发店的托尼老师终于听懂了一次什么叫稍微修短一点点，剪完之后整体清爽多了，下次还来这家。"),
    ("chat", "你上次推荐给我的那款人体工学椅我买回来了，腰托支撑确实很到位，坐一整天写代码腰也不怎么酸了。"),
    ("work", "各位同事，本周五下午三点将在四楼第一会议室召开季度产品复盘会，请各模块负责人提前准备好十分钟以内的简短汇报材料。"),
    ("work", "这份采购合同里的付款节点和违约条款法务已经审完了，标黄的两处修改意见麻烦跟供应商再沟通确认一下，今天下班前定稿。"),
    ("work", "新版本的灰度测试反馈整体比较平稳，目前崩溃率控制在万分之二以内，如果没有新的阻塞性问题，预计明晚八点开启全量推送。"),
    ("work", "客户那边希望把报表导出的文件格式除了表格之外再增加一个便携文档选项，我评估了一下改动不大，两天之内可以联调完。"),
    ("work", "麻烦行政同学帮忙预定一下下周三去上海出差的往返高铁票，尽量选靠窗的位置，酒店就订在客户公司地铁两站路以内就行。"),
    ("work", "刚才跟设计团队对齐了新版设置页面的视觉细节，把原本折叠太深的常用开关提到了首屏，并且加上了实时预览效果。"),
    ("work", "由于月底财务扎账，所有需要在本月入账的差旅票据和招待费电子发票，请务必在二十五号中午十二点前提交审批流程。"),
    ("work", "这次跨部门联调之所以推进得这么顺利，主要是前期接口协议文档定义得很清晰，前后端并行开发几乎没有返工。"),
    ("work", "关于用户反馈部分安卓机型语音识别偶发无响应的问题，我们已经定位到了窗口焦点切换时的竞态条件，并在热修复分支里解决了。"),
    ("work", "今年新招的几位实习生上手速度非常快，代码规范意识也不错，带教老师平时可以多给他们安排一些独立闭环的小特性练练手。"),
    ("tech_med", "在移动端部署轻量化大语言模型时，词表大小往往决定了输出层矩阵乘法的耗时占比，合理裁剪冗余外文词条能显著降低首字延迟。"),
    ("tech_med", "双拼输入法通过将声母和韵母分别映射到固定按键，把每个汉字的平均击键次数压缩到了两次，熟练之后长句输入节奏感极佳。"),
    ("tech_med", "当数据库单表数据量突破千万行以后，深度分页查询会扫描大量无用记录，改用基于游标的主键连续翻页可以把响应时间稳定在毫秒级。"),
    ("tech_med", "春季花粉浓度升高容易诱发过敏性鼻炎，出门佩戴防护口罩、回家后用生理盐水冲洗鼻腔，能够有效缓解打喷嚏和鼻塞症状。"),
    ("tech_med", "长期低头看手机会让颈椎承受成倍的压力，建议每隔四十五分钟起身活动一下肩颈，把显示器垫高到与视线平齐的高度。"),
    ("tech_med", "口服抗生素必须严格按照医嘱足量足疗程服用，不能因为烧退了或者嗓子不疼了就擅自停药，否则容易筛选出耐药菌株。"),
    ("tech_med", "在语音活动检测算法里，利用前两百毫秒的静音帧自适应估计环境底噪，可以避免空调风扇嗡鸣声导致录音一直无法自动截断。"),
    ("tech_med", "使用容器控制组限制编译任务的最大处理器配额和内存上限，能够防止大型并行构建把整台宿主机拖进内存耗尽死机的状态。"),
    ("tech_med", "成年人每天保证七到八个小时的高质量睡眠，不仅有助于记忆巩固和情绪稳定，还能显著改善白天的注意力集中程度。"),
    ("tech_med", "针对打字过程中常见的相邻按键误触与前后鼻音混淆，结合键盘物理几何距离与拼音音理图谱联合打分，能把纠错准确率提升一大截。"),
    ("modern", "现在大家周末越来越喜欢去周边小城反向旅游了，不用在热门景区人挤人，找一家安静的老茶馆坐一下午反而更放松。"),
    ("modern", "自从小区楼下开了家二十四小时生鲜便利店，晚上下班回来顺手买把青菜和一块豆腐，十分钟就能搞定一顿清淡可口的晚餐。"),
    ("modern", "以前买电子产品总是盲目追求顶配参数，真正用上两年才明白，机身轻便、续航扎实、系统不折腾才是每天都能感知到的幸福感。"),
    ("modern", "每到换季整理衣柜的时候总会怀疑人生，明明去年塞得满满当当，拿出来一看却总觉得今年没有一件衣服能穿出门。"),
    ("modern", "这几年国产开源工具链进步确实神速，不管是端侧推理框架还是跨平台桌面组件，文档齐全而且社区响应速度也特别快。"),
    ("modern", "养猫之后最大的变化就是手机相册内存告急，哪怕它只是揣着小手在窗台上晒太阳打哈欠，也忍不住连拍几十张照片。"),
    ("modern", "夏天傍晚最惬意的事情，莫过于吹着江边凉爽的晚风慢跑五公里，出一身透汗之后再回家冲个温水澡。"),
    ("modern", "很多人收藏夹里攒了几百篇干货教程和健身视频，总以为点个收藏就等于学会了，其实真正动手做一遍比看十遍都管用。"),
    ("modern", "好的产品交互从来不需要写长篇大论的使用说明书，用户凭直觉点两下就能顺畅完成目标，这背后往往藏着无数次细节打磨。"),
    ("modern", "不管是做开源项目还是写日常工具，能持续收到真实用户的吐槽和反馈其实是一件特别幸运的事，每次修完痛点都能肉眼可见地变好用。"),
    ("prose", "深秋的清晨带着一丝微凉的雾气，银杏树叶在阳光下泛着温暖的金黄，踩在厚厚的落叶上发出清脆好听的沙沙声。"),
    ("prose", "江南的雨总是下得不紧不慢，青石板路被洗得发亮，巷子深处偶尔传来几声清脆的自行车铃响，转眼又融进了朦胧的水汽里。"),
    ("prose", "老街拐角那家开了三十年的烧饼铺天刚蒙蒙亮就生起了炉火，烤得焦香酥脆的芝麻烧饼一出炉，半条街都能闻到麦香。"),
    ("prose", "火车穿过漫长的隧道，窗外豁然开朗，连绵起伏的青山与错落有致的梯田在蓝天白云下铺展开来，像一幅流动的水彩画。"),
    ("prose", "小时候夏夜停电反而是最快乐的时刻，一家人搬着竹床坐在院子里摇着蒲扇乘凉，听长辈讲那些百听不厌的民间故事。"),
    ("prose", "真正让人感到安心的关系，大概就是哪怕两个人坐在一起各自看书不说话，也不会觉得丝毫尴尬，空气里都是自在的味道。"),
    ("prose", "冬日午后的阳光斜斜地洒在书桌一角，泡上一杯热气袅袅的茉莉花茶，翻开一本搁置已久的旧书，时间仿佛都慢了下来。"),
    ("prose", "海浪一层接一层地拍打着礁石，溅起细碎洁白的泡沫，远处的灯塔在暮色渐浓的海面上亮起了温暖而坚定的光芒。"),
    ("prose", "走过那么多繁华喧嚣的大都市，最让人魂牵梦绕的依然是故乡炊烟升起时的那碗家常菜，平淡却装满了岁月的踏实。"),
    ("prose", "春风拂过湖面，泛起层层细密的涟漪，岸边垂柳抽出了嫩绿的新芽，几只燕子贴着水面轻巧地掠过，带来了春天的讯息。"),
]


def load_model_and_tokenizer(model_id: str, device: str):
    print(f"\n{'=' * 72}\n[LOAD] {model_id}\n{'=' * 72}", flush=True)
    t0 = time.perf_counter()
    tokenizer = AutoTokenizer.from_pretrained(model_id, trust_remote_code=True)
    cfg = AutoConfig.from_pretrained(model_id, trust_remote_code=True)
    archs = getattr(cfg, "architectures", None) or []

    model = None
    dtype = torch.bfloat16 if torch.cuda.is_available() and torch.cuda.is_bf16_supported() else torch.float16

    if any("ForConditionalGeneration" in a for a in archs) or getattr(cfg, "text_config", None) is not None:
        # e.g., Qwen3.5-0.8B-Base uses Qwen3_5ForConditionalGeneration (early-fusion multimodal base)
        try:
            from transformers import AutoModelForImageTextToText
            model = AutoModelForImageTextToText.from_pretrained(
                model_id, dtype=dtype, device_map=device, trust_remote_code=True
            )
        except Exception as e1:
            print(f"[INFO] AutoModelForImageTextToText fallback ({e1}), trying AutoModelForCausalLM...", flush=True)

    if model is None:
        try:
            model = AutoModelForCausalLM.from_pretrained(
                model_id, torch_dtype=dtype, device_map=device, trust_remote_code=True
            )
        except TypeError:
            model = AutoModelForCausalLM.from_pretrained(
                model_id, dtype=dtype, device_map=device, trust_remote_code=True
            )

    model.eval()
    load_sec = time.perf_counter() - t0

    # Count parameters (for multimodal Qwen3.5, also report language-backbone-only params!)
    total_params = sum(p.numel() for p in model.parameters())
    vision_params = sum(
        p.numel() for n, p in model.named_parameters() if "visual" in n.lower() or "vision" in n.lower()
    )
    lm_params = total_params - vision_params

    vocab_size = getattr(cfg, "vocab_size", None)
    if vocab_size is None and getattr(cfg, "text_config", None) is not None:
        vocab_size = getattr(cfg.text_config, "vocab_size", len(tokenizer))
    vocab_size = vocab_size or len(tokenizer)

    print(
        f"[LOADED] {model_id} in {load_sec:.1f}s | total_params={total_params/1e6:.1f}M "
        f"(lm_params={lm_params/1e6:.1f}M) | vocab={vocab_size}",
        flush=True,
    )
    return model, tokenizer, {
        "total_params_m": round(total_params / 1e6, 1),
        "lm_params_m": round(lm_params / 1e6, 1),
        "vocab_size": int(vocab_size),
        # Realistic Q4_K_M GGUF size estimate (~0.58 bytes/param + embeddings overhead)
        "est_q4_k_m_mb": round((lm_params * 0.60) / (1024 * 1024), 1),
    }


@torch.inference_mode()
def score_continuations(
    model,
    tokenizer,
    prefix: str,
    candidates: list[str],
    device: str,
) -> list[float]:
    """Compute exact conditional log-probability log P(cand | prefix) for each candidate."""
    prefix_ids = tokenizer.encode(prefix, add_special_tokens=False)
    if not prefix_ids:
        prefix_ids = [tokenizer.bos_token_id or 0]

    scores: list[float] = []
    # Batch all candidates for fast single-pass evaluation
    full_seqs: list[list[int]] = []
    cand_spans: list[tuple[int, int]] = []
    for cand in candidates:
        full_ids = tokenizer.encode(prefix + cand, add_special_tokens=False)
        # Find divergence or suffix start cleanly even when BPE merges across boundary
        common = 0
        max_c = min(len(prefix_ids), len(full_ids))
        while common < max_c and prefix_ids[common] == full_ids[common]:
            common += 1
        start_idx = max(1, common)
        full_seqs.append(full_ids)
        cand_spans.append((start_idx, len(full_ids)))

    max_len = max(len(s) for s in full_seqs)
    pad_id = tokenizer.pad_token_id if tokenizer.pad_token_id is not None else 0
    input_tensor = torch.full((len(full_seqs), max_len), pad_id, dtype=torch.long, device=device)
    attn_mask = torch.zeros((len(full_seqs), max_len), dtype=torch.long, device=device)
    for i, seq in enumerate(full_seqs):
        input_tensor[i, : len(seq)] = torch.tensor(seq, dtype=torch.long, device=device)
        attn_mask[i, : len(seq)] = 1

    out = model(input_ids=input_tensor, attention_mask=attn_mask, use_cache=False)
    logits = out.logits.float()  # [B, L, V]
    log_probs = F.log_softmax(logits, dim=-1)

    for i, (start_idx, end_idx) in enumerate(cand_spans):
        seq = full_seqs[i]
        lp_sum = 0.0
        # Also include boundary token probability if BPE merged across prefix/cand boundary
        for pos in range(start_idx, end_idx):
            tok_id = seq[pos]
            lp_sum += float(log_probs[i, pos - 1, tok_id].item())
        scores.append(lp_sum)
    return scores


@torch.inference_mode()
def generate_top5_continuations(
    model,
    tokenizer,
    prefix: str,
    device: str,
    max_new_tokens: int = 5,
) -> tuple[list[str], float]:
    """Run 5-beam exact continuation (no sampling randomness) and measure latency (ms)."""
    ids = tokenizer.encode(prefix, add_special_tokens=False)
    inp = torch.tensor([ids], dtype=torch.long, device=device)

    if torch.cuda.is_available():
        torch.cuda.synchronize()
    t0 = time.perf_counter()

    # Manual lightweight 5-beam search over raw logits so every architecture (including VLM/custom) works identically
    beam_width = 5
    beams: list[tuple[list[int], float]] = [([], 0.0)]

    for step in range(max_new_tokens):
        batch_seqs = [ids + b_ids for b_ids, _ in beams]
        inp_batch = torch.tensor(batch_seqs, dtype=torch.long, device=device)
        out = model(input_ids=inp_batch, use_cache=False)
        next_logits = out.logits[:, -1, :].float()
        next_lp = F.log_softmax(next_logits, dim=-1)
        topk_lp, topk_ids = torch.topk(next_lp, k=beam_width * 2, dim=-1)

        candidates: list[tuple[list[int], float]] = []
        seen_seqs: set[tuple[int, ...]] = set()
        for b_idx, (prev_ids, prev_score) in enumerate(beams):
            for k_idx in range(beam_width * 2):
                tid = int(topk_ids[b_idx, k_idx].item())
                lp = float(topk_lp[b_idx, k_idx].item())
                new_seq = prev_ids + [tid]
                key = tuple(new_seq)
                if key not in seen_seqs:
                    seen_seqs.add(key)
                    candidates.append((new_seq, prev_score + lp))
        candidates.sort(key=lambda x: x[1], reverse=True)
        beams = candidates[:beam_width]

    if torch.cuda.is_available():
        torch.cuda.synchronize()
    elapsed_ms = (time.perf_counter() - t0) * 1000.0

    texts: list[str] = []
    for b_ids, _ in beams:
        full_txt = tokenizer.decode(ids + b_ids, skip_special_tokens=True)
        if full_txt.startswith(prefix):
            cont = full_txt[len(prefix) :]
        else:
            cont = tokenizer.decode(b_ids, skip_special_tokens=True)
        texts.append(cont.strip())
    return texts, elapsed_ms


@torch.inference_mode()
def compute_corpus_bpc(
    model,
    tokenizer,
    passages: list[tuple[str, str]],
    device: str,
) -> tuple[float, dict[str, float], float]:
    """Compute exact tokenizer-agnostic Bits-Per-Character (BPC) across natural Chinese passages."""
    total_nll_bits = 0.0
    total_chars = 0
    genre_nll: dict[str, float] = {}
    genre_chars: dict[str, int] = {}

    if torch.cuda.is_available():
        torch.cuda.synchronize()
    t0 = time.perf_counter()
    total_tokens = 0

    ln2 = math.log(2.0)
    for genre, text in passages:
        ids = tokenizer.encode(text, add_special_tokens=False)
        if len(ids) < 2:
            continue
        total_tokens += len(ids)
        inp = torch.tensor([ids], dtype=torch.long, device=device)
        out = model(input_ids=inp, use_cache=False)
        logits = out.logits[0, :-1, :].float()
        targets = torch.tensor(ids[1:], dtype=torch.long, device=device)
        nll_nats = float(F.cross_entropy(logits, targets, reduction="sum").item())
        nll_bits = nll_nats / ln2
        # Count prediction span characters (all characters after the first token)
        first_tok_str = tokenizer.decode([ids[0]], skip_special_tokens=False)
        pred_chars = max(1, len(text) - len(first_tok_str))

        total_nll_bits += nll_bits
        total_chars += pred_chars
        genre_nll[genre] = genre_nll.get(genre, 0.0) + nll_bits
        genre_chars[genre] = genre_chars.get(genre, 0) + pred_chars

    if torch.cuda.is_available():
        torch.cuda.synchronize()
    elapsed_ms = (time.perf_counter() - t0) * 1000.0
    ms_per_passage = elapsed_ms / max(1, len(passages))

    overall_bpc = total_nll_bits / max(1, total_chars)
    per_genre = {
        g: round(genre_nll[g] / max(1, genre_chars[g]), 4)
        for g in sorted(genre_nll.keys())
    }
    return round(overall_bpc, 4), per_genre, round(ms_per_passage, 2)


@torch.inference_mode()
def evaluate_overall_multi_corpus(
    model,
    tokenizer,
    overall_items: list[dict[str, Any]],
    device: str,
    batch_size: int = 32,
) -> dict[str, Any]:
    """Evaluate 1,196-item Stratified Overall Multi-Corpus Set (all 10 corpus families / 26 sources):
      A) Conditional Continuation BPC: -log2 P(out | ctx) / len(out) across all 1,196 real pairs
         (both overall and per-group across all 10 corpus families).
      B) 10-Way Same-Length Real-Corpus Contrastive Next-Phrase Ranking across 500 stratified items
         (50 per corpus family: Top-1, Top-3, MRR, and per-group Top-1%).
    """
    pad_id = tokenizer.pad_token_id if tokenizer.pad_token_id is not None else 0
    ln2 = math.log(2.0)

    # --- Part A: Batched Conditional BPC on all 1,196 (ctx -> out) pairs ---
    encoded_pairs: list[tuple[str, list[int], int, int]] = []
    for it in overall_items:
        ctx = it["ctx"]
        out_str = it["out"]
        ctx_ids = tokenizer.encode(ctx, add_special_tokens=False)
        full_ids = tokenizer.encode(ctx + out_str, add_special_tokens=False)
        if len(full_ids) < 2:
            continue
        common = 0
        max_c = min(len(ctx_ids), len(full_ids))
        while common < max_c and ctx_ids[common] == full_ids[common]:
            common += 1
        start_idx = max(1, common)
        if start_idx >= len(full_ids):
            start_idx = len(full_ids) - 1
        encoded_pairs.append((it["group"], full_ids, start_idx, max(1, len(out_str))))

    total_cond_bits = 0.0
    total_out_chars = 0
    grp_bits: dict[str, float] = {}
    grp_chars: dict[str, int] = {}

    for b0 in range(0, len(encoded_pairs), batch_size):
        chunk = encoded_pairs[b0 : b0 + batch_size]
        max_len = max(len(x[1]) for x in chunk)
        inp = torch.full((len(chunk), max_len), pad_id, dtype=torch.long, device=device)
        mask = torch.zeros((len(chunk), max_len), dtype=torch.long, device=device)
        for i, (_, seq, _, _) in enumerate(chunk):
            inp[i, : len(seq)] = torch.tensor(seq, dtype=torch.long, device=device)
            mask[i, : len(seq)] = 1
        logits = model(input_ids=inp, attention_mask=mask, use_cache=False).logits.float()
        log_probs = F.log_softmax(logits, dim=-1)
        for i, (grp, seq, s_idx, n_chars) in enumerate(chunk):
            nll_nats = 0.0
            for pos in range(s_idx, len(seq)):
                nll_nats -= float(log_probs[i, pos - 1, seq[pos]].item())
            bits = nll_nats / ln2
            total_cond_bits += bits
            total_out_chars += n_chars
            grp_bits[grp] = grp_bits.get(grp, 0.0) + bits
            grp_chars[grp] = grp_chars.get(grp, 0) + n_chars

    overall_cond_bpc = round(total_cond_bits / max(1, total_out_chars), 4)
    per_group_cond_bpc = {
        g: round(grp_bits[g] / max(1, grp_chars[g]), 4)
        for g in sorted(grp_bits.keys())
    }

    # --- Part B: 500 Stratified 10-Way Same-Length Contrastive Ranking ---
    contrast_items = [it for it in overall_items if it.get("distractors_9")]
    c_top1 = 0
    c_top3 = 0
    c_mrr = 0.0
    grp_c_hits: dict[str, list[int]] = {}

    # Batch 5 items * 10 candidates = 50 sequences per forward pass
    items_per_step = 5
    for idx0 in range(0, len(contrast_items), items_per_step):
        batch_its = contrast_items[idx0 : idx0 + items_per_step]
        flat_seqs: list[list[int]] = []
        flat_spans: list[tuple[int, int]] = []
        for it in batch_its:
            ctx = it["ctx"]
            cands = [it["out"]] + list(it["distractors_9"])
            ctx_ids = tokenizer.encode(ctx, add_special_tokens=False)
            for cand in cands:
                f_ids = tokenizer.encode(ctx + cand, add_special_tokens=False)
                common = 0
                mc = min(len(ctx_ids), len(f_ids))
                while common < mc and ctx_ids[common] == f_ids[common]:
                    common += 1
                s_idx = max(1, common)
                if s_idx >= len(f_ids):
                    s_idx = max(1, len(f_ids) - 1)
                flat_seqs.append(f_ids)
                flat_spans.append((s_idx, len(f_ids)))

        max_len = max(len(s) for s in flat_seqs)
        inp = torch.full((len(flat_seqs), max_len), pad_id, dtype=torch.long, device=device)
        mask = torch.zeros((len(flat_seqs), max_len), dtype=torch.long, device=device)
        for i, seq in enumerate(flat_seqs):
            inp[i, : len(seq)] = torch.tensor(seq, dtype=torch.long, device=device)
            mask[i, : len(seq)] = 1

        logits = model(input_ids=inp, attention_mask=mask, use_cache=False).logits.float()
        log_probs = F.log_softmax(logits, dim=-1)

        flat_scores: list[float] = []
        for i, (s_idx, e_idx) in enumerate(flat_spans):
            seq = flat_seqs[i]
            lp = 0.0
            for pos in range(s_idx, e_idx):
                lp += float(log_probs[i, pos - 1, seq[pos]].item())
            flat_scores.append(lp)

        for b_i, it in enumerate(batch_its):
            sc10 = flat_scores[b_i * 10 : (b_i + 1) * 10]
            ranked = sorted(range(10), key=lambda k: sc10[k], reverse=True)
            rank = ranked.index(0) + 1
            if rank == 1:
                c_top1 += 1
            if rank <= 3:
                c_top3 += 1
            c_mrr += 1.0 / rank
            grp = it["group"]
            grp_c_hits.setdefault(grp, [0, 0])
            grp_c_hits[grp][1] += 1
            if rank == 1:
                grp_c_hits[grp][0] += 1

    n_c = max(1, len(contrast_items))
    per_group_contrast_top1 = {
        g: round(100.0 * ok / tot, 1)
        for g, (ok, tot) in sorted(grp_c_hits.items())
    }
    return {
        "overall_items_count": len(encoded_pairs),
        "overall_cond_bpc": overall_cond_bpc,
        "overall_per_group_cond_bpc": per_group_cond_bpc,
        "overall_10way_count": len(contrast_items),
        "overall_10way_top1_pct": round(100.0 * c_top1 / n_c, 2),
        "overall_10way_top3_pct": round(100.0 * c_top3 / n_c, 2),
        "overall_10way_mrr": round(c_mrr / n_c, 4),
        "overall_per_group_10way_top1_pct": per_group_contrast_top1,
    }


def evaluate_single_model(
    model_id: str,
    device: str,
    overall_items: list[dict[str, Any]],
) -> dict[str, Any]:
    model, tokenizer, meta = load_model_and_tokenizer(model_id, device)
    try:
        # Warmup GPU kernels
        _ = score_continuations(model, tokenizer, "你好，今天天气", ["真好", "一般"], device)

        # 0. Primary Stratified Overall Multi-Corpus Benchmark (1,196 items across ALL 26 sources!)
        overall_stats = evaluate_overall_multi_corpus(model, tokenizer, overall_items, device)

        # 1. Contextual Next-Word Ranking (60 cases)
        nw_top1 = 0
        nw_top3 = 0
        nw_mrr = 0.0
        cat_hits: dict[str, list[int]] = {}
        for cat, prefix, gold, distractors in NEXT_WORD_CASES:
            cands = [gold] + distractors
            scores = score_continuations(model, tokenizer, prefix, cands, device)
            ranked = sorted(range(len(cands)), key=lambda i: scores[i], reverse=True)
            gold_rank = ranked.index(0) + 1
            if gold_rank == 1:
                nw_top1 += 1
            if gold_rank <= 3:
                nw_top3 += 1
            nw_mrr += 1.0 / gold_rank
            cat_hits.setdefault(cat, [0, 0])
            cat_hits[cat][1] += 1
            if gold_rank == 1:
                cat_hits[cat][0] += 1

        n_nw = len(NEXT_WORD_CASES)
        cat_acc = {
            cat: round(100.0 * ok / tot, 1)
            for cat, (ok, tot) in cat_hits.items()
        }

        # 2. Open-Ended Top-5 Continuation Hit Rate & Exam-Contamination Check (40 cases)
        open_top1 = 0
        open_top5 = 0
        exam_polluted = 0
        latencies_ms: list[float] = []
        sample_generations: list[dict[str, Any]] = []

        for idx, (prefix, accepted) in enumerate(OPEN_GEN_CASES):
            beams, lat_ms = generate_top5_continuations(model, tokenizer, prefix, device, max_new_tokens=4)
            latencies_ms.append(lat_ms)
            if any(any(m in b for m in EXAM_POLLUTION_MARKERS) for b in beams):
                exam_polluted += 1
            top1_ok = bool(beams) and any(beams[0].startswith(a) or a in beams[0][: max(2, len(a) + 1)] for a in accepted)
            top5_ok = any(
                any(b.startswith(a) or a in b[: max(2, len(a) + 1)] for a in accepted)
                for b in beams
            )
            if top1_ok:
                open_top1 += 1
            if top5_ok:
                open_top5 += 1
            if idx < 8:
                sample_generations.append({"prefix": prefix, "top3": beams[:3], "hit5": top5_ok})

        n_open = len(OPEN_GEN_CASES)

        # 3. Contextual Homophone Disambiguation (50 minimal sets)
        homo_top1 = 0
        homo_mrr = 0.0
        for prefix, gold, homophones in HOMOPHONE_CASES:
            # Deduplicate distractors safely while keeping gold at index 0
            clean_dist = [d for d in dict.fromkeys(homophones) if d != gold]
            cands = [gold] + clean_dist
            scores = score_continuations(model, tokenizer, prefix, cands, device)
            ranked = sorted(range(len(cands)), key=lambda i: scores[i], reverse=True)
            gold_rank = ranked.index(0) + 1
            if gold_rank == 1:
                homo_top1 += 1
            homo_mrr += 1.0 / gold_rank

        n_homo = len(HOMOPHONE_CASES)

        # 4. Natural Corpus BPC (lower = stronger natural Chinese intuition)
        overall_bpc, genre_bpc, prefill_ms = compute_corpus_bpc(model, tokenizer, NATURAL_CORPUS, device)

        # Composite Associativity Index (0..100, weighted heavily on the 1,196-item Overall Multi-Corpus Set!)
        nw_top1_pct = 100.0 * nw_top1 / n_nw
        open_top5_pct = 100.0 * open_top5 / n_open
        homo_top1_pct = 100.0 * homo_top1 / n_homo
        ov_top1_pct = overall_stats["overall_10way_top1_pct"]
        ov_cond_bpc = overall_stats["overall_cond_bpc"]
        # Conditional continuation BPC typically ranges ~3.2..6.2 bits/char (lower = better)
        ov_bpc_score = max(0.0, min(100.0, (6.5 - ov_cond_bpc) / 3.5 * 100.0))
        composite_assoc = round(
            0.35 * ov_top1_pct
            + 0.25 * ov_bpc_score
            + 0.15 * nw_top1_pct
            + 0.15 * homo_top1_pct
            + 0.10 * open_top5_pct,
            2,
        )

        lat_sorted = sorted(latencies_ms)
        p50_beam_ms = round(lat_sorted[len(lat_sorted) // 2], 2)

        res = {
            "model_id": model_id,
            **meta,
            "composite_associativity_score": composite_assoc,
            **overall_stats,
            "next_word_top1_pct": round(nw_top1_pct, 2),
            "next_word_top3_pct": round(100.0 * nw_top3 / n_nw, 2),
            "next_word_mrr": round(nw_mrr / n_nw, 4),
            "next_word_by_category_pct": cat_acc,
            "open_gen_top1_pct": round(100.0 * open_top1 / n_open, 2),
            "open_gen_top5_pct": round(open_top5_pct, 2),
            "exam_contamination_pct": round(100.0 * exam_polluted / n_open, 2),
            "homophone_top1_pct": round(homo_top1_pct, 2),
            "homophone_mrr": round(homo_mrr / n_homo, 4),
            "natural_bpc": overall_bpc,
            "genre_bpc": genre_bpc,
            "beam5_4step_p50_ms": p50_beam_ms,
            "passage_prefill_avg_ms": prefill_ms,
            "sample_generations": sample_generations,
        }
        print(
            f"[RESULT] {model_id} -> Assoc={composite_assoc} | Overall10Way@1={ov_top1_pct}% "
            f"(Top3={overall_stats['overall_10way_top3_pct']}%) | OverallCondBPC={ov_cond_bpc} | "
            f"NextWord@1={res['next_word_top1_pct']}% | OpenGen@5={res['open_gen_top5_pct']}% | "
            f"Homo@1={res['homophone_top1_pct']}% | Beam5_p50={p50_beam_ms}ms",
            flush=True,
        )
        return res
    finally:
        del model
        del tokenizer
        gc.collect()
        if torch.cuda.is_available():
            torch.cuda.empty_cache()


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--models", nargs="+", default=DEFAULT_MODELS)
    parser.add_argument("--overall_jsonl", default="overall_multi_corpus_eval.jsonl")
    parser.add_argument("--out", default="associativity_benchmark_results.json")
    args = parser.parse_args()

    overall_items: list[dict[str, Any]] = []
    with open(args.overall_jsonl, encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if line:
                overall_items.append(json.loads(line))

    device = "cuda" if torch.cuda.is_available() else "cpu"
    gpu_name = torch.cuda.get_device_name(0) if torch.cuda.is_available() else "CPU"
    print(
        f"[BENCH] Device={device} ({gpu_name}) | Models={len(args.models)} | "
        f"OverallMultiCorpus={len(overall_items)} items",
        flush=True,
    )

    results: list[dict[str, Any]] = []
    errors: dict[str, str] = {}
    for mid in args.models:
        try:
            r = evaluate_single_model(mid, device, overall_items)
            results.append(r)
        except Exception as exc:
            import traceback
            tb = traceback.format_exc()
            print(f"[ERROR] Failed on {mid}:\n{tb}", flush=True)
            errors[mid] = str(exc)

    results.sort(key=lambda x: x["composite_associativity_score"], reverse=True)
    payload = {
        "gpu": gpu_name,
        "timestamp": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "counts": {
            "overall_multi_corpus_items": len(overall_items),
            "overall_10way_contrastive": sum(1 for x in overall_items if x.get("distractors_9")),
            "next_word_cases": len(NEXT_WORD_CASES),
            "open_gen_cases": len(OPEN_GEN_CASES),
            "homophone_cases": len(HOMOPHONE_CASES),
            "bpc_passages": len(NATURAL_CORPUS),
        },
        "results": results,
        "errors": errors,
    }
    with open(args.out, "w", encoding="utf-8") as f:
        json.dump(payload, f, ensure_ascii=False, indent=2)

    print("\n" + "=" * 112)
    print("FINAL OVERALL MULTI-CORPUS ASSOCIATIVITY LEADERBOARD (1,196 Stratified Items Across 26 Corpora)")
    print("=" * 112)
    header = (
        f"{'Model':<30} | {'Assoc':>6} | {'Ov10W@1':>7} | {'OvCondBPC↓':>10} | "
        f"{'NW@1':>6} | {'Homo@1':>6} | {'Open@5':>6} | {'Exam%':>5} | {'Q4_MB':>6} | {'BeamMs':>6}"
    )
    print(header)
    print("-" * len(header))
    for r in results:
        print(
            f"{r['model_id']:<30} | {r['composite_associativity_score']:>6.2f} | "
            f"{r['overall_10way_top1_pct']:>6.1f}% | {r['overall_cond_bpc']:>10.4f} | "
            f"{r['next_word_top1_pct']:>5.1f}% | {r['homophone_top1_pct']:>5.1f}% | "
            f"{r['open_gen_top5_pct']:>5.1f}% | {r['exam_contamination_pct']:>4.1f}% | "
            f"{r['est_q4_k_m_mb']:>6.1f} | {r['beam5_4step_p50_ms']:>5.1f}"
        )
    print("=" * 112, flush=True)


if __name__ == "__main__":
    main()
