#!/system/bin/sh
cd /data/local/tmp/agentos || exit 1
umask 077
export LD_LIBRARY_PATH=/apex/com.android.i18n/lib64:/apex/com.android.art/lib64:/apex/com.android.runtime/lib64:/system/lib64
exec ./agentosd </dev/null >agentosd.log 2>&1