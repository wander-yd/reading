"""Generate Liseur's Traditional Chinese strings from its Simplified ones.

usage: make_zh_hant.py LISEUR_CHECKOUT OUTPUT_DIR

Needs opencc-python-reimplemented. OpenCC's Taiwan phrase table does most of
the work; TERMS holds the app-specific wording it gets wrong. The result is
written as an overlay that mirrors the checkout's layout.
"""
import sys
from pathlib import Path

from opencc import OpenCC

SOURCE = "values-b+zh+Hans"
TARGET = "values-b+zh+Hant"

# Applied in order to the converted text.
TERMS = [
    ('存放 EPUB 的', '存放 EPUB 或 MOBI 的'),
    ('要斷開 %1$s 嗎', '要中斷與 %1$s 的連線嗎'),
    ('向前或向後移動', '往後或往前移動'),
    ('自動向前滾動', '自動往下捲動'),
    ('向後翻', '翻上一頁'),
    ('向前翻', '翻下一頁'),
    ('互換向後和向前', '互換上一頁和下一頁'),
    ('>向後<', '>上一頁<'),
    ('>向前<', '>下一頁<'),
    ('控制元件', '控制項'),
    ('專案符號列表', '項目符號清單'),
    ('以下專案', '以下項目'),
    ('選區已擴充套件', '選取範圍已擴大'),
    ('擴充套件選區', '擴大選取範圍'),
    ('選區', '選取範圍'),
    ('退出登入', '登出'),
    ('退出 BookOrbit', '登出 BookOrbit'),
    ('開源許可', '開放原始碼授權'),
    ('MIT 許可', 'MIT 授權'),
    ('開源', '開放原始碼'),
    ('斷開連線', '中斷連線'),
    ('斷開', '中斷'),
    ('本地網路', '區域網路'),
    ('本地', '本機'),
    ('賬', '帳'),
    ('自定義', '自訂'),
    ('重置', '重設'),
    ('高階', '進階'),
    ('許可權', '權限'),
    ('訪問', '存取'),
    ('字號', '字級'),
    ('滾動', '捲動'),
    ('響應', '回應'),
    ('高亮', '螢光標記'),
    ('批註', '筆記'),
    ('生詞本', '生詞簿'),
    ('伴侶', '夥伴'),
    ('墨水屏', '電子紙'),
    ('睡眠定時器', '睡眠計時器'),
    ('點按', '輕觸'),
    ('豎屏', '直向'),
    ('豎排', '直排'),
    ('恢復', '還原'),
    ('還原同步', '恢復同步'),
    ('還原進度同步', '恢復進度同步'),
    ('橫屏', '橫向'),
    ('令牌', '權杖'),
    ('後臺', '背景'),
    ('臺', '台'),
    ('移動資料', '行動數據'),
    ('分割槽', '分區'),
    ('後設資料', '中繼資料'),
    ('詞元', 'token'),
    ('模板', '範本'),
    ('崩潰', '當機'),
    ('會話', '工作階段'),
    ('憑據', '憑證'),
    ('影象', '影像'),
    ('聯網', '連網'),
    ('透過郵件', '透過電子郵件'),
    ('型別', '類型'),
    ('引數', '參數'),
    ('獲取', '取得'),
    ('壓縮包', '壓縮檔'),
    ('短語', '片語'),
    ('按周', '按週'),
    ('4 周', '4 週'),
    ('>周<', '>週<'),
    ('您', '你'),
    ('主頁', '首頁'),
    ('盲文', '點字'),
    ('日漫', '日本漫畫'),
    ('搭建', '架設'),
    ('檢測', '偵測'),
    ('服務提供方', '服務供應商'),
    ('當前', '目前'),
    ('對勾', '打勾'),
    ('退出專注', '離開專注'),
    ('常規', '標準'),
]


def convert(text, cc):
    out = cc.convert(text)
    out = out.replace("“", "「").replace("”", "」")
    out = out.replace("‘", "『").replace("’", "』")
    for wrong, right in TERMS:
        out = out.replace(wrong, right)
    return out


def main(checkout, output):
    cc = OpenCC("s2twp")
    for flavor in ("main", "play", "foss"):
        for path in sorted((checkout / "app/src" / flavor / "res" / SOURCE).glob("*.xml")):
            target = output / "app/src" / flavor / "res" / TARGET / path.name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(convert(path.read_text("utf-8"), cc), "utf-8")
            print(target)


if __name__ == "__main__":
    main(Path(sys.argv[1]), Path(sys.argv[2]))
