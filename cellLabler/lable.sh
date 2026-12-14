#!/bin/bash

# Default quantity
count=1

gen_lable() {
    uuid=$(uuidgen | head -c 18)
    #echo $uuid
    qrencode -o qr.png -v 2 -m 0 -s 2 $uuid

    uuid1=${uuid:0:4}
    uuid2=${uuid:4:4}
    uuid3=${uuid:9:4}
    uuid4=${uuid:14:4}
    convert +antialias -background white -fill "#000000" -font DejaVu-Sans-Mono-Bold -gravity center label:"$uuid1\n$uuid2\n$uuid3\n$uuid4" -scale x75 -threshold 50% -bordercolor white -border 7x0 uuid.png

    convert margin10.png margin10.png margin10.png qr.png uuid.png qr.png uuid.png qr.png uuid.png qr.png margin10.png margin10.png margin10.png +append ${uuid}.png
    
    echo "$uuid"
}

# Check if $1 exists
if [ -n "$1" ]; then
    
    # Check if the argument is a valid positive integer
    if [[ "$1" =~ ^[0-9]+$ ]]; then
        count="$1"
    fi
fi

# For-loop 'count-1' number of times without forwarding final bit of tape
    for (( i=1; i<=count-1; i++ )); do
	    #echo $i
	    img=$(gen_lable)
        ./ptouch-print -c --chain  --image $img.png
        sleep 4
    done	
	    
# Final lable with full forwarding
#echo "FINAL"
img=$(gen_lable)
./ptouch-print -c --image $img.png


