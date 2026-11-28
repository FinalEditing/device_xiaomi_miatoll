#! /vendor/bin/sh

#
# Copyright (c) 2019-2021 Qualcomm Technologies, Inc.
# All Rights Reserved.
# Confidential and Proprietary - Qualcomm Technologies, Inc.
#
# Copyright (c) 2019 The Linux Foundation. All rights reserved.
#

export PATH=/vendor/bin

soc_id=`getprop ro.vendor.qti.soc_id`
if [ "$soc_id" -eq 415 ] || [ "$soc_id" -eq 439 ] || [ "$soc_id" -eq 450 ] || [ "$soc_id" -eq 475 ] || [ "$soc_id" -eq 497 ] || [ "$soc_id" -eq 498 ] || [ "$soc_id" -eq 499 ] || [ "$soc_id" -eq 515 ]; then
    setprop persist.vendor.hvdcp_opti.start 2
    exit 0
fi

if [ "$soc_id" -eq 441 ] || [ "$soc_id" -eq 471 ]; then
	#Scuba does not support usb-pd or charge pumps
	find /sys/class/power_supply/battery/ -type f  -maxdepth 1 | xargs chown system.system
	find /sys/class/power_supply/bms/ -type f -maxdepth 1 | xargs chown system.system
	find /sys/class/power_supply/main/ -type f -maxdepth 1 | xargs chown system.system
	find /sys/class/power_supply/usb/ -type f -maxdepth 1 | xargs chown system.system
else
	for psy in /sys/class/power_supply/*; do
		if [ -d "$psy" ]; then
			find "$psy/" -maxdepth 1 -type f 2>/dev/null | xargs chown system.system 2>/dev/null
		fi
	done
	find /sys/class/usbpd/usbpd0/ -maxdepth 1 -type f 2>/dev/null | xargs chown system.system 2>/dev/null
	find /sys/class/qc-vdm/ -maxdepth 1 -type f 2>/dev/null | xargs chown system.system 2>/dev/null
	find /sys/class/charge_pump/ -maxdepth 1 -type f 2>/dev/null | xargs chown system.system 2>/dev/null
	find /sys/class/qcom-battery/ -maxdepth 1 -type f 2>/dev/null | xargs chown system.system 2>/dev/null

	for i in 0 1 2 3 4 5 6 7 8 9
	do
		devname=`cat /sys/bus/iio/devices/iio:device$i/name`
		if [[ "$devname" == *smb* ]] || [[ "$devname" == *qg* ]] || [[ "$devname" == *div2_cp* ]] || [[ "$devname" == *div2-cp* ]]; then
			find /sys/bus/iio/devices/iio:device$i/ -type f -maxdepth 1 | xargs chown system.system
		fi
	done
fi

setprop persist.vendor.hvdcp_opti.start 1
