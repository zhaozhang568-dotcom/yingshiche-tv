# 影视车 TV

影视车电视端，独立仓库，与手机端更新不同步，只有扫码打通。

- 包名 `com.yingshiche.mobile.tv`，版本 1.7.4 起小步提
- 32+64 合一包，在线更新指向本仓 Releases（update-target: tv）
- 界面底子：[FeiPlay-TV](https://github.com/wentuo121/FeiPlay-TV) `feiplay-tv` 分支原生大屏界面（哥哥已同意复制加工），上游 [Koreplay](https://github.com/ingriddaleusag-dotcom/Koreplay)
- 添加保留：扫码同步/推送、听书、赞助荣誉墙、弹幕扫码与降级链、登录同步、启动视频/首次部署、顶栏日期星期天气、语音搜索
- 打通：Node 接口（index.js.md5）、网页嗅探（type0）、IJK 内核、Trakt 双向同步
- 砍掉：下载（TV 没用，不做下载入口）

## 协议

GNU Affero General Public License v3.0，全文见 [LICENSE](LICENSE)，
版权与第三方来源见 [NOTICE](NOTICE)。本仓公开提供完整对应源码，
二次开发修改已在提交历史与更新日志中标注。
