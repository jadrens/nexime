# Android 默认词库来源

以下是 APK 内置词库的来源。原始词库与新增来源的许可分别适用。

| APK 资源 | 来源与处理 |
| --- | --- |
| `rime_base_words.sqlite.gz` | NexIME 原有 SQLite 运行时快照。基础拼音和扩展词来自 [雾凇拼音](https://github.com/iDvel/rime-ice) 及本地 [墨奇词库快照](https://github.com/gaboolic/rime-shuangpin-fuzhuma/tree/c7c6de782c14c27541f7a8ce12be900f1f046f43)。地名及领域扩展、笔画、带声调读音、拆字、联想的已知输入见 [构建脚本](../../../../../../package/dicts/enrich_places_and_hotwords.py)。英语词表见 [英语词库脚本](../../../../../../package/dicts/build_english_lexicon.py)。快照内已有五笔 86 表，上游来源、原始表文件及精确版本未记录。 |
| `single_chars.json.gz` | [墨奇词库快照](https://github.com/gaboolic/rime-shuangpin-fuzhuma/tree/c7c6de782c14c27541f7a8ce12be900f1f046f43/cn_dicts) 的 `8105`、`41448` 单字表及辅助码。已知上游包括雾凇拼音（GPL-3.0）、[Unicode 16.0 Unihan](https://www.unicode.org/Public/16.0.0/ucd/)（Unicode-3.0）和 [pinyin-data](https://github.com/mozillazg/pinyin-data) 的汉典读音（MIT）。 |
| `custom_phrases.json` | NexIME 现有默认短语，采用 [词库构建器](../../../../../../package/dicts/build_dicts.ts) 所定义的 Rime 短语表格式。 |
| `typo_graph.json` | NexIME 默认键盘邻键纠错表，由 [词库构建器](../../../../../../package/dicts/build_dicts.ts) 生成。 |
| `opencc_compact.tsv.gz` | [OpenCC](https://github.com/BYVoid/OpenCC) 的繁简转换数据，Apache 2.0。由 [OpenCC 构建脚本](../../../../../../package/dicts/build_opencc_tables.py) 生成。 |
| `ja_kanji_dict.tsv` | 与 [NexIME Core 的日语词表](https://github.com/jadrens/nexime/blob/1216b7b/core/runtime/data/ja_kanji_dict.tsv) 字节一致。该文件最初引入时未记录更早的上游。 |

## 拼音词库增量

- [phrase-pinyin-data 0.20.1](https://github.com/mozillazg/phrase-pinyin-data/blob/99b9fa87503f6598c94dd7c083c170b71675410b/pinyin.txt)，Copyright (c) 2017 mozillazg，MIT。取 `pinyin.txt` 中经 OpenCC 确认为简体的多字词，去掉声调并校验音节后，以权重 1 追加 3,804 条。原有词条的排序、权重及其他 SQLite 表保留。
- [Rime Pinyin Simp](https://github.com/rime/rime-pinyin-simp/blob/0c6861ef7420ee780270ca6d993d18d4101049d0/pinyin_simp.dict.yaml)，源自 Android Open Source Project PinyinIME，Apache 2.0。此快照去重后新增 0 条。

已知来源的许可和声明随 APK 一起打包，见本目录 `licenses/`。

## 离线手写模板

手写识别完全在设备上运行，不下载模型，不上传笔画。运行
`python3 package/dicts/build_handwriting_templates.py` 可重新生成以下 `assets/handwriting/` 数据；
上游版本在脚本中固定。生成器保留每笔等弧长采样的 5 个坐标点，等比例归一化并量化为 8 位。

- `zh_handwriting.bin.gz`：2026-12-10 从 [MakeMeAHanzi graphics.txt](https://github.com/skishore/makemeahanzi/blob/bddc96d41bef78427ed0e034e9f7e31d71fd1b92/graphics.txt)
  选取 6,500 个字（用 `single_chars.json.gz` 排序），翻转 Y 轴后归一化及重采样中心线。
  原始字形来自 Arphic Technology Co., Ltd. 的 AR PL KaitiM GB 和 AR PL UKai；
  此数据按 [Arphic Public License](licenses/ARPHICPL.TXT) 分发。MakeMeAHanzi 的 LGPL
  只适用于未使用的 `dictionary.txt`，不适用于 `graphics.txt`。
- `ja_handwriting.bin.gz`：笔画数据来自 [KanjiVG](https://kanjivg.tagaini.net/)（Copyright © Ulrich Apel，后续
  贡献者见[项目记录](https://github.com/KanjiVG/kanjivg/graphs/contributors)），按
  [CC BY-SA 3.0](licenses/KanjiVG-CC-BY-SA-3.0.txt) 分发。假名和部分汉字使用
  [CyIME 的 KanjiVG 笔画及其增强变体][japanese-template-source]
  （CyIME 项目许可 [GPL-3.0](licenses/GPL-3.0.txt)，未复用应用代码或模型）；余下字形采样自
  [KanjiVG SVG](https://github.com/KanjiVG/kanjivg/tree/9b39713b8901dbd8ac7fc69d27935168e3e44553/kanji)。
  常用汉字范围（2,136 字）使用 [kanji-data](https://github.com/davidluzgouveia/kanji-data/tree/00fd7079c3890f430759536f91aa5e854ec0ca4f)
  （[MIT](licenses/kanji-data-MIT.txt)）所汇总的 EDRDG KANJIDIC 年级分类；不包含其读音、释义等数据。

[japanese-template-source]: https://github.com/Cyletix/CyIME/tree/608b73fd2afa0861c7c98b6155250dbdef38d505/app/src/main/assets/handwriting
