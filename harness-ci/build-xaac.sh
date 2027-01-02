# Builds the decoder of libxaac from the commit that tools/testdata/libxaac.py pins. Result: ~/xaac-tools/xaacdec
set -ex; sudo apt-get update -qq; sudo apt-get install -y -qq cmake ninja-build gcc > /dev/null
python3 -I tools/testdata/libxaac.py "$HOME/xaac-build"
mkdir -p "$HOME/xaac-tools"; cp "$(find "$HOME/xaac-build" -name xaacdec -type f -perm -u+x | head -1)" "$HOME/xaac-tools/xaacdec"
ls -l "$HOME/xaac-tools"; ldd "$HOME/xaac-tools/xaacdec"
