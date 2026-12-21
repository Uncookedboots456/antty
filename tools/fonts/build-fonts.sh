#!/usr/bin/env bash
# 生成内置的终端字体（按 tools/fonts/fonts.lock 下载、核对 SHA-256），产物写进 app/src/main/assets/fonts/ 并提交：
#   MapleMono-{Regular,Bold}.ttf         Maple Mono 原样（OFL-1.1，没有保留字体名）
#   OpenMono-{Regular,Bold}.ttf          OpenMono Nerd 去掉私用区的图标（OFL-1.1，没有保留字体名，允许修改后再发布）。
#                                        用 Nerd 版不用普通版：普通版有 341 个字（箭头、省略号、破折号…）是两格宽，不适合终端
#   SymbolsNerdFontMono-Regular.ttf      Nerd Fonts 的纯图标字体原样（MIT + 各图标集的许可，见 NOTICE），
#                                        排在所有终端字体后面当回退，所以内置和导入的字体都能显示 Nerd 图标
# 许可文本复制到 licenses/。
#
# 需要：curl、sha256sum、unzip、tar（xz）、python3（建 venv 装钉住版本的 fonttools）。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
LOCK="$ROOT/tools/fonts/fonts.lock"
WORK="$ROOT/build/fonts"
OUT="$ROOT/app/src/main/assets/fonts"
LIC="$ROOT/licenses"

lock_field() { awk -v n="$1" -v f="$2" '$1==n{print $f; exit}' "$LOCK"; }

# 下载一个锁文件条目并核对 SHA-256，输出本地路径
fetch() {
	local name="$1" url sum file
	url="$(lock_field "$name" 3)"; sum="$(lock_field "$name" 4)"
	[ -n "$url" ] && [ -n "$sum" ] || { echo "锁文件里缺 $name" >&2; exit 1; }
	case "$url" in https://*) ;; *) echo "只允许 https：$url" >&2; exit 1 ;; esac
	file="$WORK/dl/$name-$(basename "$url")"
	mkdir -p "$WORK/dl"
	if [ ! -f "$file" ] || [ "$(sha256sum "$file" | cut -d' ' -f1)" != "$sum" ]; then
		curl -fL --proto '=https' --retry 3 -o "$file.part" "$url"
		mv "$file.part" "$file"
	fi
	[ "$(sha256sum "$file" | cut -d' ' -f1)" = "$sum" ] || { echo "$name 的 SHA-256 不对" >&2; exit 1; }
	echo "$file"
}

# 解到单独的空目录（下载的东西不和脚本放一起）
unpack() {
	local file="$1" dir="$2"
	rm -rf "$dir"; mkdir -p "$dir"
	case "$file" in
		*.zip) unzip -q "$file" -d "$dir" ;;
		*.tar.xz) tar -xJf "$file" -C "$dir" ;;
		*) echo "不认识的包：$file" >&2; exit 1 ;;
	esac
}

one() { # 在目录里找唯一一个叫这个名字的文件
	local f
	f="$(find "$1" -type f -name "$2")"
	[ "$(printf '%s\n' "$f" | grep -c .)" = 1 ] || { echo "$1 里找不到唯一的 $2" >&2; exit 1; }
	printf '%s\n' "$f"
}

FT_VERSION="$(lock_field fonttools 2)"
VENV="$WORK/venv"
if [ ! -x "$VENV/bin/pyftsubset" ] || [ "$("$VENV/bin/python" -I -c 'import fontTools; print(fontTools.version)')" != "$FT_VERSION" ]; then
	rm -rf "$VENV"
	python3 -m venv "$VENV"
	"$VENV/bin/pip" -q install "fonttools==$FT_VERSION"
fi

mkdir -p "$OUT" "$LIC"

# Maple Mono：原样
unpack "$(fetch maple-mono)" "$WORK/x/maple"
for w in Regular Bold; do cp "$(one "$WORK/x/maple" "MapleMono-$w.ttf")" "$OUT/MapleMono-$w.ttf"; done
cp "$(one "$WORK/x/maple" LICENSE.txt)" "$LIC/OFL-1.1-MapleMono.txt"

# OpenMono Nerd：去掉私用区（U+E000–F8FF、U+F0000 以后）的图标，其余字形、OpenType 特性、名字表都留着
unpack "$(fetch openmono-nerd)" "$WORK/x/openmono"
for w in Regular Bold; do
	"$VENV/bin/pyftsubset" "$(one "$WORK/x/openmono" "OpenMonoNerd-$w.ttf")" \
		--unicodes='U+0000-DFFF,U+F900-EFFFF' --layout-features='*' --glyph-names --name-IDs='*' --name-languages='*' \
		--notdef-outline --no-hinting --desubroutinize --output-file="$OUT/OpenMono-$w.ttf"
done
cp "$(one "$WORK/x/openmono" OFL.txt)" "$LIC/OFL-1.1-OpenMono.txt"

# Nerd Fonts 纯图标字体：原样
unpack "$(fetch nerd-symbols)" "$WORK/x/nerd"
cp "$(one "$WORK/x/nerd" SymbolsNerdFontMono-Regular.ttf)" "$OUT/SymbolsNerdFontMono-Regular.ttf"
cp "$(one "$WORK/x/nerd" LICENSE)" "$LIC/MIT-NerdFonts.txt"

ls -l "$OUT"
