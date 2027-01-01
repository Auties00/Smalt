# The version of MP4Box of this machine, for the part that only looks at the tools
command -v MP4Box; MP4Box -version 2>&1 | head -2; grep MP4Box oracle-versions.tsv
