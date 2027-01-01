package com.keyferry.app

import com.keyferry.app.backup.AutoBackup
import com.keyferry.app.backup.WebDavClient
import com.keyferry.app.backup.WebDavFile
import com.keyferry.app.encode.InputMethod
import com.keyferry.app.data.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

/** WebDAV 地址/文件名/列表解析/滚动保留与自动备份周期的纯 JVM 单测。 */
class WebDavClientTest {

    @Test
    fun `地址规范化补协议并去掉首尾空格`() {
        assertEquals("https://dav.example.com/dav", WebDavClient.normalizeBaseUrl("  dav.example.com/dav  ").toString())
        assertEquals("http://192.168.1.5:5244/dav/", WebDavClient.normalizeBaseUrl("http://192.168.1.5:5244/dav/").toString())
        val error = runCatching { WebDavClient.normalizeBaseUrl("   ") }.exceptionOrNull()
        assertTrue(error?.message?.contains("WebDAV 地址") == true)
    }

    @Test
    fun `固定目录为keyferry且不重复拼接`() {
        assertEquals(
            "https://dav.example.com/dav/keyferry/",
            WebDavClient.folderUrl("https://dav.example.com/dav/").toString(),
        )
        assertEquals(
            "https://dav.example.com/dav/keyferry/",
            WebDavClient.folderUrl("https://dav.example.com/dav").toString(),
        )
        assertEquals(
            "https://dav.example.com/keyferry/",
            WebDavClient.folderUrl("https://dav.example.com").toString(),
        )
        assertEquals(
            "https://dav.example.com/dav/keyferry/",
            WebDavClient.folderUrl("https://dav.example.com/dav/keyferry/").toString(),
        )
    }

    @Test
    fun `旧版完整文件地址自动取父目录`() {
        assertEquals(
            "https://dav.example.com/dav/backups/keyferry/",
            WebDavClient.folderUrl("https://dav.example.com/dav/backups/latest.kfb").toString(),
        )
    }

    @Test
    fun `中文路径编码正确且备份文件路径在keyferry下`() {
        val folder = WebDavClient.folderUrl("https://example.com/我的备份")
        assertEquals(listOf("我的备份", "keyferry", ""), folder.pathSegments)
        val file = WebDavClient.fileUrl(folder, "keyferry-backup-20260101-120000.kfb")
        assertEquals(
            listOf("我的备份", "keyferry", "keyferry-backup-20260101-120000.kfb"),
            file.pathSegments,
        )
        assertTrue(WebDavClient.isManagedFileName("keyferry-backup-20260101-120000.kfb"))
        assertFalse(WebDavClient.isManagedFileName("other.kfb"))
        assertFalse(WebDavClient.isManagedFileName("keyferry-backup-.kfb"))
    }

    @Test
    fun `备份文件名可生成并可解析回同一时刻`() {
        val utc = TimeZone.getTimeZone("UTC")
        val now = 1_767_268_800_000L
        val name = WebDavClient.newBackupFileName(now, utc)
        assertEquals("keyferry-backup-20260101-120000.kfb", name)
        assertEquals(now, WebDavClient.parseTimestamp(name, utc))
        assertNull(WebDavClient.parseTimestamp("not-a-backup.kfb", utc))
    }

    @Test
    fun `列表按时间新到旧排序`() {
        val utc = TimeZone.getTimeZone("UTC")
        val old = WebDavFile("keyferry-backup-20260101-100000.kfb")
        val mid = WebDavFile("keyferry-backup-20260101-110000.kfb")
        val new = WebDavFile("keyferry-backup-20260102-090000.kfb")
        val sorted = WebDavClient.sortNewestFirst(listOf(mid, old, new))
        assertEquals(listOf(new.name, mid.name, old.name), sorted.map { it.name })
        assertEquals(1_767_268_800_000L, WebDavClient.parseTimestamp("keyferry-backup-20260101-120000.kfb", utc)!!)
    }

    @Test
    fun `滚动保留支持7、15、30份并始终删除最旧`() {
        fun files(count: Int) = (1..count).map { i ->
            val day = (i + 1).toString().padStart(2, '0')
            WebDavFile("keyferry-backup-202601${day}-100000.kfb")
        }
        assertEquals(emptyList<String>(), WebDavClient.expiredFiles(files(7), 7).map { it.name })
        assertEquals(1, WebDavClient.expiredFiles(files(8), 7).size)
        assertEquals("keyferry-backup-20260102-100000.kfb", WebDavClient.expiredFiles(files(8), 7).first().name)

        assertEquals(emptyList<String>(), WebDavClient.expiredFiles(files(15), 15).map { it.name })
        assertEquals(1, WebDavClient.expiredFiles(files(16), 15).size)
        assertEquals(emptyList<String>(), WebDavClient.expiredFiles(files(30), 30).map { it.name })
        assertEquals(2, WebDavClient.expiredFiles(files(32), 30).size)
    }

    @Test
    fun `PROPFIND解析只保留keyferry备份文件`() {
        val folder = WebDavClient.folderUrl("https://dav.example.com/dav")!!
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <d:multistatus xmlns:d="DAV:">
              <d:response>
                <d:href>/dav/keyferry/</d:href>
                <d:propstat><d:prop>
                  <d:getlastmodified>Fri, 01 Jan 2026 12:00:00 GMT</d:getlastmodified>
                  <d:resourcetype><d:collection/></d:resourcetype>
                </d:prop></d:propstat>
              </d:response>
              <d:response>
                <d:href>/dav/keyferry/keyferry-backup-20260101-120000.kfb</d:href>
                <d:propstat><d:prop>
                  <d:getcontentlength>2048</d:getcontentlength>
                  <d:getlastmodified>Fri, 01 Jan 2026 12:00:00 GMT</d:getlastmodified>
                  <d:resourcetype/>
                </d:prop></d:propstat>
              </d:response>
              <d:response>
                <d:href>/dav/keyferry/other.txt</d:href>
                <d:propstat><d:prop>
                  <d:getcontentlength>10</d:getcontentlength>
                  <d:resourcetype/>
                </d:prop></d:propstat>
              </d:response>
              <d:response>
                <d:href>/dav/keyferry/keyferry-backup-20260102-130000.kfb</d:href>
                <d:propstat><d:prop>
                  <d:getcontentlength>4096</d:getcontentlength>
                  <d:resourcetype/>
                </d:prop></d:propstat>
              </d:response>
            </d:multistatus>
        """.trimIndent()
        val files = WebDavClient.parsePropfind(xml, folder)
        assertEquals(2, files.size)
        assertEquals("keyferry-backup-20260101-120000.kfb", files[0].name)
        assertEquals(2048L, files[0].size)
        assertEquals("keyferry-backup-20260102-130000.kfb", files[1].name)
        assertEquals(4096L, files[1].size)
    }

    @Test
    fun `HTTP与网络错误给出可读中文原因`() {
        assertTrue(WebDavClient.httpErrorMessage("上传备份", 401).contains("用户名或密码"))
        assertTrue(WebDavClient.httpErrorMessage("上传备份", 405).contains("WebDAV"))
        assertTrue(WebDavClient.httpErrorMessage("创建 keyferry 文件夹", 409).contains("目录"))
        assertTrue(WebDavClient.httpErrorMessage("上传备份", 507).contains("空间不足"))
        assertTrue(WebDavClient.describeThrowable(javax.net.ssl.SSLHandshakeException("bad")).contains("证书"))
        assertTrue(WebDavClient.describeThrowable(java.net.UnknownHostException("x")).contains("域名解析"))
    }

    @Test
    fun `WAF拦截页识别为通用防火墙提示`() {
        val wafHtml = "<!DOCTYPE html><html><title>403 - Web Application Firewall</title></html>"
        val wafMsg = WebDavClient.wafBlockMessage("上传备份", 403, wafHtml)
        assertTrue(wafMsg?.contains("上传备份失败") == true)
        assertTrue(wafMsg?.contains("服务器防火墙（WAF）") == true)
        assertTrue(wafMsg?.contains("不是目录权限问题") == true)
        assertTrue(wafMsg?.contains("服务器或网盘后台") == true)
        assertTrue(WebDavClient.wafBlockMessage("上传备份", 403, "<h1>403 WAF blocked</h1>")?.contains("WAF") == true)
        assertTrue(WebDavClient.wafBlockMessage("上传备份", 403, "denied by Web Application Firewall")?.contains("WAF") == true)
        assertNull(WebDavClient.wafBlockMessage("上传备份", 403, "Forbidden"))
        assertNull(WebDavClient.wafBlockMessage("上传备份", 401, wafHtml))
    }

    @Test
    fun `输入方式默认脚本串口且顺序固定`() {
        assertEquals(
            listOf("script", "udisk", "gbk", "ucs", "vuc"),
            InputMethod.entries.map { it.key },
        )
        assertEquals(InputMethod.SCRIPT, InputMethod.DEFAULT)
        assertEquals(InputMethod.SCRIPT, InputMethod.fromKey(null))
        assertEquals("script", Settings.DEFAULT_ALT_ENC)
    }

    @Test
    fun `自动备份默认档位为24小时`() {
        assertEquals("24h", Settings.DEFAULT_AUTO_MODE)
        assertEquals("24h", Settings.normalizeAutoMode(null))
        assertEquals("24h", Settings.normalizeAutoMode("1h"))
        assertEquals("24h", Settings.normalizeAutoMode("2h"))
        assertEquals("24h", Settings.normalizeAutoMode("bad"))
        assertEquals("off", Settings.normalizeAutoMode("off"))
        assertEquals("4h", Settings.normalizeAutoMode("4h"))
        assertEquals("8h", Settings.normalizeAutoMode("8h"))
        assertEquals("24h", Settings.normalizeAutoMode("24h"))
        assertEquals("48h", Settings.normalizeAutoMode("48h"))
    }

    @Test
    fun `自动备份只提供固定档位`() {
        assertEquals(listOf("off", "4h", "8h", "24h", "48h"), AutoBackup.MODE_OPTIONS)
        assertEquals(null, AutoBackup.hoursOf("off"))
        assertEquals(4L, AutoBackup.hoursOf("4h"))
        assertEquals(8L, AutoBackup.hoursOf("8h"))
        assertEquals(24L, AutoBackup.hoursOf("24h"))
        assertEquals(48L, AutoBackup.hoursOf("48h"))
        assertEquals(null, AutoBackup.hoursOf("1h"))
        assertEquals(null, AutoBackup.hoursOf("2h"))
        assertEquals(null, AutoBackup.hoursOf("30m"))
        assertEquals("每 24 小时", AutoBackup.labelOf("24h"))
        assertEquals("每 48 小时", AutoBackup.labelOf("48h"))
    }

    @Test
    fun `自动备份到期与下一次触发计算`() {
        val hour = 3_600_000L
        val now = 100 * hour
        assertNull(AutoBackup.nextTriggerAt("off", 0L, now))
        assertEquals(now + 4 * hour, AutoBackup.nextTriggerAt("4h", 0L, now))
        assertEquals(now + 23 * hour, AutoBackup.nextTriggerAt("24h", 99 * hour, now))
        assertEquals(now + 1_000L, AutoBackup.nextTriggerAt("8h", 90 * hour, now))
        assertFalse(AutoBackup.isOverdue("4h", 0L, now))
        assertFalse(AutoBackup.isOverdue("4h", 99 * hour, now))
        assertTrue(AutoBackup.isOverdue("4h", 96 * hour, now))
        assertTrue(AutoBackup.isOverdue("48h", 52 * hour, now))
        assertFalse(AutoBackup.isOverdue("off", 1L, now))
        assertTrue(AutoBackup.isRecentRun(now - 5_000L, now))
        assertFalse(AutoBackup.isRecentRun(now - 60_000L, now))
        assertFalse(AutoBackup.isRecentRun(0L, now))
        assertFalse(AutoBackup.isRecentRun(now + 1_000L, now))
    }
}
