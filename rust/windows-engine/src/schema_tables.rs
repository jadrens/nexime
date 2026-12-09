pub const SYLLABLES: &str = "a ai an ang ao ba bai ban bang bao bei ben beng bi bian biao bie bin bing bo bu ca cai can cang cao ce cen ceng cha chai chan chang chao che chen cheng chi chong chou chu chua chuai chuan chuang chui chun chuo ci cong cou cu cuan cui cun cuo da dai dan dang dao de dei den deng di dia dian diao die ding diu dong dou du duan dui dun duo e ei en eng er fa fan fang fei fen feng fiao fo fou fu ga gai gan gang gao ge gei gen geng gong gou gu gua guai guan guang gui gun guo ha hai han hang hao he hei hen heng hong hou hu hua huai huan huang hui hun huo ji jia jian jiang jiao jie jin jing jiong jiu ju juan jue jun ka kai kan kang kao ke kei ken keng kong kou ku kua kuai kuan kuang kui kun kuo la lai lan lang lao le lei leng li lia lian liang liao lie lin ling liu lo long lou lu luan lun luo lv lve m ma mai man mang mao me mei men meng mi mian miao mie min ming miu mo mou mu n na nai nan nang nao ne nei nen neng ng ni nia nian niang niao nie nin ning niu nong nou nu nuan nun nuo nv nve o ou pa pai pan pang pao pei pen peng pi pian piao pie pin ping po pou pu qi qia qian qiang qiao qie qin qing qiong qiu qu quan que qun ran rang rao re ren reng ri rong rou ru rua ruan rui run ruo sa sai san sang sao se sen seng sha shai shan shang shao she shei shen sheng shi shou shu shua shuai shuan shuang shui shun shuo si song sou su suan sui sun suo ta tai tan tang tao te tei teng ti tian tiao tie ting tong tou tu tuan tui tun tuo wa wai wan wang wei wen weng wo wu xi xia xian xiang xiao xie xin xing xiong xiu xu xuan xue xun ya yan yang yao ye yi yin ying yo yong you yu yuan yue yun za zai zan zang zao ze zei zen zeng zha zhai zhan zhang zhao zhe zhei zhen zheng zhi zhong zhou zhu zhua zhuai zhuan zhuang zhui zhun zhuo zi zong zou zu zuan zui zun zuo";

pub fn microsoft_finals(key: u8) -> &'static [&'static str] {
    match key {
        b'a' => &["a"],
        b'b' => &["ou"],
        b'c' => &["iao"],
        b'd' => &["iang", "uang"],
        b'e' => &["e"],
        b'f' => &["en"],
        b'g' => &["eng"],
        b'h' => &["ang"],
        b'i' => &["i"],
        b'j' => &["an"],
        b'k' => &["ao"],
        b'l' => &["ai"],
        b'm' => &["ian"],
        b'n' => &["in"],
        b'o' => &["uo", "o"],
        b'p' => &["un"],
        b'q' => &["iu"],
        b'r' => &["uan", "er"],
        b's' => &["iong", "ong"],
        b't' => &["ve", "ue"],
        b'u' => &["u"],
        b'v' => &["ui", "ve", "ue"],
        b'w' => &["ia", "ua"],
        b'x' => &["ie"],
        b'y' => &["v", "uai"],
        b'z' => &["ei"],
        b';' => &["ing"],
        _ => &[],
    }
}

pub fn xiaohe_finals(key: u8) -> &'static [&'static str] {
    match key {
        b'a' => &["a"],
        b'b' => &["in"],
        b'c' => &["ao"],
        b'd' => &["ai"],
        b'e' => &["e"],
        b'f' => &["en"],
        b'g' => &["eng"],
        b'h' => &["ang"],
        b'i' => &["i"],
        b'j' => &["an"],
        b'k' => &["ing", "uai"],
        b'l' => &["iang", "uang"],
        b'm' => &["ian"],
        b'n' => &["iao"],
        b'o' => &["uo", "o"],
        b'p' => &["ie"],
        b'q' => &["iu"],
        b'r' => &["uan"],
        b's' => &["iong", "ong"],
        b't' => &["ve", "ue"],
        b'u' => &["u"],
        b'v' => &["v", "ui"],
        b'w' => &["ei"],
        b'x' => &["ia", "ua"],
        b'y' => &["un"],
        b'z' => &["ou"],
        _ => &[],
    }
}

pub fn ziranma_finals(key: u8) -> &'static [&'static str] {
    match key {
        b'a' => &["a"],
        b'b' => &["ou"],
        b'c' => &["iao"],
        b'd' => &["iang", "uang"],
        b'e' => &["e"],
        b'f' => &["en"],
        b'g' => &["eng"],
        b'h' => &["ang"],
        b'i' => &["i"],
        b'j' => &["an"],
        b'k' => &["ao"],
        b'l' => &["ai"],
        b'm' => &["ian"],
        b'n' => &["in"],
        b'o' => &["uo", "o"],
        b'p' => &["un"],
        b'q' => &["iu"],
        b'r' => &["uan", "er"],
        b's' => &["iong", "ong"],
        b't' => &["ve", "ue"],
        b'u' => &["u"],
        b'v' => &["v", "ui"],
        b'w' => &["ia", "ua"],
        b'x' => &["ie"],
        b'y' => &["ing", "uai"],
        b'z' => &["ei"],
        _ => &[],
    }
}

pub fn microsoft_zero_initials(pair: &str) -> Option<&'static str> {
    Some(match pair {
        "oa" | "aa" => "a",
        "ol" | "al" | "ai" => "ai",
        "oj" | "aj" | "an" => "an",
        "oh" | "ah" => "ang",
        "ok" | "ak" | "ao" => "ao",
        "oe" | "ee" => "e",
        "oz" | "ez" | "ei" => "ei",
        "of" | "ef" | "en" => "en",
        "og" | "eg" => "eng",
        "or" | "er" => "er",
        "oo" => "o",
        "ob" | "ou" => "ou",
        _ => return None,
    })
}

pub fn xiaohe_zero_initials(pair: &str) -> Option<&'static str> {
    Some(match pair {
        "aa" | "oa" => "a",
        "ah" | "oh" => "ang",
        "ai" | "od" => "ai",
        "an" | "oj" => "an",
        "ao" | "oc" => "ao",
        "ee" | "oe" => "e",
        "eg" | "og" => "eng",
        "ei" | "ow" => "ei",
        "en" | "of" => "en",
        "er" | "or" => "er",
        "oo" => "o",
        "ou" | "oz" => "ou",
        _ => return None,
    })
}

pub fn ziranma_zero_initials(pair: &str) -> Option<&'static str> {
    Some(match pair {
        "aa" | "oa" => "a",
        "ah" | "oh" => "ang",
        "ai" | "ol" => "ai",
        "an" | "oj" => "an",
        "ao" | "ok" => "ao",
        "ee" | "oe" => "e",
        "eg" | "og" => "eng",
        "ei" | "oz" => "ei",
        "en" | "of" => "en",
        "er" | "or" => "er",
        "oo" => "o",
        "ou" | "ob" => "ou",
        _ => return None,
    })
}
