# Android 默认词库来源

以下是 APK 内置词库的来源。原始词库与新增来源的许可分别适用。

| APK 资源 | 来源与处理 |
| --- | --- |
| `rime_base_words.sqlite.gz` | NexIME 原有 SQLite 运行时快照。基础拼音和扩展词来自 [雾凇拼音](https://github.com/iDvel/rime-ice) 及本地 [墨奇词库快照](https://github.com/gaboolic/rime-shuangpin-fuzhuma/tree/c7c6de782c14c27541f7a8ce12be900f1f046f43)。地名及领域扩展、笔画、带声调读音、拆字、联想的已知输入见 [构建脚本](https://github.com/jadrens/nexime/blob/89e9a86/scripts/enrich_places_and_hotwords.py)。英语词表见 [英语词库脚本](https://github.com/jadrens/nexime/blob/89e9a86/scripts/build_english_lexicon.py)。快照内已有五笔 86 表，上游来源、原始表文件及精确版本未记录。 |
| `single_chars.json.gz` | [墨奇词库快照](https://github.com/gaboolic/rime-shuangpin-fuzhuma/tree/c7c6de782c14c27541f7a8ce12be900f1f046f43/cn_dicts) 的 `8105`、`41448` 单字表及辅助码。已知上游包括雾凇拼音（GPL-3.0）、[Unicode 16.0 Unihan](https://www.unicode.org/Public/16.0.0/ucd/)（Unicode-3.0）和 [pinyin-data](https://github.com/mozillazg/pinyin-data) 的汉典读音（MIT）。 |
| `custom_phrases.json` | NexIME 现有默认短语，采用 [词库构建器](https://github.com/jadrens/nexime/blob/89e9a86/scripts/build_dicts.ts) 所定义的 Rime 短语表格式。 |
| `typo_graph.json` | NexIME 默认键盘邻键纠错表，由 [词库构建器](https://github.com/jadrens/nexime/blob/89e9a86/scripts/build_dicts.ts) 生成。 |
| `opencc_compact.tsv.gz` | [OpenCC](https://github.com/BYVoid/OpenCC) 的繁简转换数据，Apache 2.0。由 [OpenCC 构建脚本](https://github.com/jadrens/nexime/blob/89e9a86/scripts/build_opencc_tables.py) 生成。 |
| `ja_kanji_dict.tsv` | 与 [NexIME Core 的日语词表](https://github.com/jadrens/nexime/blob/1216b7b/packages/core/data/ja_kanji_dict.tsv) 字节一致。该文件最初引入时未记录更早的上游。 |

## 拼音词库增量

- [phrase-pinyin-data 0.20.1](https://github.com/mozillazg/phrase-pinyin-data/blob/99b9fa87503f6598c94dd7c083c170b71675410b/pinyin.txt)，Copyright (c) 2017 mozillazg，MIT。取 `pinyin.txt` 中经 OpenCC 确认为简体的多字词，去掉声调并校验音节后，以权重 1 追加 3,804 条。原有词条的排序、权重及其他 SQLite 表保留。
- [Rime Pinyin Simp](https://github.com/rime/rime-pinyin-simp/blob/0c6861ef7420ee780270ca6d993d18d4101049d0/pinyin_simp.dict.yaml)，源自 Android Open Source Project PinyinIME，Apache 2.0。此快照去重后新增 0 条。

已知来源的许可和声明随 APK 一起打包，见本目录 `licenses/`。
