--[[
Keeps the place in a book the same on the Kindle and the other devices,
through small files in a folder that a sync program shares.
]]
local ButtonDialog = require("ui/widget/buttondialog")
local DataStorage = require("datastorage")
local Device = require("device")
local Event = require("ui/event")
local InfoMessage = require("ui/widget/infomessage")
local LuaSettings = require("luasettings")
local UIManager = require("ui/uimanager")
local WidgetContainer = require("ui/widget/container/widgetcontainer")
local lfs = require("libs/libkoreader-lfs")
local logger = require("logger")
local md5sum = require("ffi/MD5").sumFile
-- Plugins share their modules' names, hence the long ones.
local Files = require("readingsync_files")
local Places = require("readingsync_places")

-- Seconds after opening a book or waking up to look at the other devices'
-- files again, as the sync program may need a while to fetch them.
local LOOK_AGAIN = { 5, 30, 90, 300 }
-- While reading, the file is written this many seconds after a page turn,
-- so that it can be sent before the device sleeps.
local WRITE_AFTER = 120
-- How long the way back stays on the screen.
local NOTICE_SECONDS = 15

local ReadingSync = WidgetContainer:extend{
    name = "readingsync",
    is_doc_only = true,
}

local store

local function newId()
    local random = io.open("/dev/urandom", "rb")
    local bytes = random and random:read(8)
    if random then random:close() end
    if not bytes then
        math.randomseed(os.time())
        bytes = ""
        for _ = 1, 8 do bytes = bytes .. string.char(math.random(0, 255)) end
    end
    return (bytes:gsub(".", function(byte) return string.format("%02x", byte:byte()) end))
end

function ReadingSync:init()
    if not store then
        store = LuaSettings:open(DataStorage:getSettingsDir() .. "/readingsync.lua")
        if store:hasNot("id") then
            store:saveSetting("id", newId())
            store:flush()
        end
    end
    self.id = store:readSetting("id")
    -- By MD5: `books` is what our file says, `seen` the date of the last
    -- place of another device that was taken over or turned down.
    self.books = store:readSetting("books", {})
    self.seen = store:readSetting("seen", {})
    self.look = function() self:offer() end
    self.write_later = function() self:save() end
    self.ui.menu:registerToMainMenu(self)
end

function ReadingSync:isOn()
    return store:nilOrTrue("on")
end

--- The MD5 of the whole file, which is what the other apps know a book by.
function ReadingSync:hash(path)
    local hashes = store:readSetting("hashes", {})
    local file = lfs.attributes(path)
    if not file then return nil end
    local known = hashes[path]
    if not known or known.size ~= file.size or known.modified ~= file.modification then
        known = { size = file.size, modified = file.modification, md5 = md5sum(path) }
        hashes[path] = known
    end
    return known.md5
end

function ReadingSync:onReaderReady()
    -- After KOReader has put the book at its own place.
    UIManager:nextTick(function() self:start() end)
end

function ReadingSync:start()
    -- Pages of a PDF are not for this.
    if self.md5 or not self:isOn() or not self.ui.document or self.ui.document.info.has_pages then return end
    local path = self.ui.document.file
    self.root = Files.root(path, G_reader_settings:readSetting("home_dir"))
    if not self.root then return end
    self.md5 = self:hash(path)
    if not self.md5 then return end
    self.places = Places:new(self.ui)
    self:settle()
    self:lookAgain()

    local place = self:newer()
    if not place then return end
    if self.books[self.md5] or self.ui.document:getCurrentPage() == 1 then
        self:take(place)
        self:showWayBack(place)
    else
        -- Read here before this plugin was, so nobody knows which is later.
        self:ask(place)
    end
end

--- Remembers the page on the screen, so that only leaving it counts as reading.
function ReadingSync:settle()
    self.page = self.ui.document:getCurrentPage()
    self.pages = self.ui.document:getPageCount()
    self.rendering = self.ui.rolling and self.ui.rolling.rendering_hash
end

function ReadingSync:lookAgain()
    -- A page turned from now on must not hide a place that is still on its way.
    local book = self.books[self.md5]
    self.known = book and Files.time(book.lastRead) or 0
    UIManager:unschedule(self.look)
    for _, seconds in ipairs(LOOK_AGAIN) do
        UIManager:scheduleIn(seconds, self.look)
    end
end

--- The latest place of another device, if this one has not read since.
function ReadingSync:newer()
    local place = Files.latest(self.root, self.id, self.md5)
    if place and place.time > self.known and place.time > (self.seen[self.md5] or 0) then
        return place
    end
end

function ReadingSync:move(action)
    self.moving = true
    local ok, problem = pcall(action)
    self.moving = false
    if not ok then logger.warn("ReadingSync:", problem) end
    self:settle()
end

--- Goes to `place` and keeps the date it was read on, or two devices would go on overtaking each other.
function ReadingSync:take(place)
    self.before = {
        xpointer = self.ui.document:getXPointer(),
        page = self.ui.document:getCurrentPage(),
        book = self.books[self.md5],
    }
    self.ui.link:addCurrentLocationToStack()
    self:move(function() self.places:go(place, Event) end)
    self.turned = nil
    -- An older place is only gone to by choice, which makes it the latest again.
    local book = self.books[self.md5]
    local older = book and Files.time(book.lastRead) > place.time
    self:record(place, older and Files.date(os.time()) or place.lastRead)
    self:turnDown(place)
end

function ReadingSync:turnDown(place)
    self.seen[self.md5] = math.max(place.time, self.seen[self.md5] or 0)
    store:flush()
end

function ReadingSync:goBack()
    local before = self.before
    self:move(function() self.ui:handleEvent(Event:new("GotoXPointer", before.xpointer)) end)
    self.turned = nil
    self.books[self.md5] = before.book
    self:write()
end

local function describe(place)
    return string.format("「%s」%s讀到 %d%%", place.device or "另一台裝置",
        os.date(" %m/%d %H:%M ", math.floor(place.time)), place.percent)
end

function ReadingSync:show(title, buttons, seconds)
    self:closeDialog()
    local dialog
    for _, button in ipairs(buttons) do
        local action = button.callback
        button.callback = function()
            self:closeDialog()
            if action and self.ui.document then action() end
        end
    end
    dialog = ButtonDialog:new{ title = title, title_align = "center", buttons = { buttons } }
    self.message = dialog
    UIManager:show(dialog)
    if seconds then
        self.close_later = function() self:closeDialog() end
        UIManager:scheduleIn(seconds, self.close_later)
    end
end

function ReadingSync:closeDialog()
    if self.close_later then
        UIManager:unschedule(self.close_later)
        self.close_later = nil
    end
    if self.message then
        UIManager:close(self.message)
        self.message = nil
    end
end

function ReadingSync:showWayBack(place)
    if self.ui.document:getCurrentPage() == self.before.page then return end
    self:show(describe(place) .. "，已經翻到那裡。", {
        { text = "返回", callback = function() self:goBack() end },
        { text = "好" },
    }, NOTICE_SECONDS)
end

function ReadingSync:ask(place)
    self:show(describe(place) .. "，要翻到那裡嗎？", {
        { text = "留在這裡", callback = function() self:turnDown(place) end },
        { text = "翻過去", callback = function()
            self:take(place)
            self:showWayBack(place)
        end },
    })
end

function ReadingSync:offer()
    if not self.md5 or not self.ui.document or not self:isOn() then return end
    if self.message and UIManager:isWidgetShown(self.message) then return end
    local place = self:newer()
    if place then self:ask(place) end
end

function ReadingSync:onPageUpdate(page)
    if not self.md5 or self.moving or not page or page == self.page then return end
    local rendering = self.ui.rolling and self.ui.rolling.rendering_hash
    if self.rendering ~= rendering or self.pages ~= self.ui.document:getPageCount() then
        -- Another font or margin moved the text, nobody turned a page.
        self:settle()
        return
    end
    self.page = page
    self.turned = os.time()
    if not self.waiting then
        self.waiting = true
        UIManager:scheduleIn(WRITE_AFTER, self.write_later)
    end
end

function ReadingSync:onPosUpdate(_, page)
    self:onPageUpdate(page)
end

function ReadingSync:record(place, last_read)
    local props = self.ui.doc_props or {}
    local authors = props.authors
    self.books[self.md5] = {
        root = self.root,
        title = props.display_title or props.title or self.ui.document.file:match("([^/]*)$"),
        author = authors and authors ~= "" and authors:gsub("\n", ", ") or nil,
        percent = place.percent,
        fraction = place.fraction,
        href = place.href,
        progression = place.progression,
        spine = place.spine,
        lastRead = last_read,
        finished = self:isFinished(),
    }
end

function ReadingSync:isFinished()
    local summary = self.ui.doc_settings:readSetting("summary")
    return summary ~= nil and summary.status == "complete"
end

function ReadingSync:write()
    store:flush()
    if not Files.write(self.root, self.id, Device:isKindle() and "Kindle" or Device.model, self.books) then
        logger.warn("ReadingSync: could not write to", self.root)
    end
end

--- Notes where the last page turn led, and brings our file up to date.
function ReadingSync:save()
    UIManager:unschedule(self.write_later)
    self.waiting = false
    if not self.md5 or not self.ui.document or not self:isOn() then return end
    if self.turned then
        self:record(self.places:get(), Files.date(self.turned))
        self.turned = nil
    elseif self.books[self.md5] then
        self.books[self.md5].finished = self:isFinished()
    end
    self:write()
end

function ReadingSync:onSaveSettings()
    self:save()
end

function ReadingSync:onSuspend()
    self:save()
    UIManager:unschedule(self.look)
end

function ReadingSync:onResume()
    if self.md5 then self:lookAgain() end
end

function ReadingSync:onCloseDocument()
    self:save()
    UIManager:unschedule(self.look)
    self:closeDialog()
    self.md5 = nil
end

function ReadingSync:addToMainMenu(menu_items)
    menu_items.readingsync = {
        text = "閱讀進度同步",
        sorting_hint = "tools",
        sub_item_table = {
            {
                text = "接著其他裝置的進度讀",
                checked_func = function() return self:isOn() end,
                callback = function()
                    if self:isOn() then
                        self:save()
                        UIManager:unschedule(self.look)
                    end
                    store:flipNilOrTrue("on")
                    store:flush()
                    if self.md5 then self:lookAgain() else self:start() end
                end,
            },
            {
                text = "看其他裝置讀到哪裡",
                callback = function() self:lookNow() end,
            },
        },
    }
end

function ReadingSync:lookNow()
    local problem
    if self.ui.document.info.has_pages then
        problem = "PDF 這類固定版面的檔案不會同步。"
    elseif not self:isOn() then
        problem = "進度同步已關閉。"
    elseif not self.md5 then
        problem = "這本書不在同步的資料夾裡。"
    end
    local place = not problem and Files.latest(self.root, self.id, self.md5)
    if place then
        self:ask(place)
    else
        UIManager:show(InfoMessage:new{ text = problem or "其他裝置還沒有這本書的進度。\n資料夾：" .. self.root })
    end
end

return ReadingSync
