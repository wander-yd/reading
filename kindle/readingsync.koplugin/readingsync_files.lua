--[[
The progress files in the synced folder: `.reading/progress-<id>.json`, one
for each device. Every device writes its own and only reads the others.
]]
local lfs = require("libs/libkoreader-lfs")
local rapidjson = require("rapidjson")
local util = require("util")

local Files = {}

local FORMAT, VERSION = "reading-app-progress", 1

local function isFolder(path)
    return lfs.attributes(path, "mode") == "directory"
end

--- The synced folder a book is in, or nil. `home` is KOReader's books folder.
function Files.root(book, home)
    local shared, above = nil, {}
    local folder = book:match("^(.*)/[^/]*$")
    while folder and folder ~= "" do
        if isFolder(folder .. "/.reading") then return folder end
        -- Syncthing puts this in the folder it syncs.
        if not shared and lfs.attributes(folder .. "/.stfolder") then shared = folder end
        above[folder] = true
        folder = folder:match("^(.*)/[^/]*$")
    end
    home = home and home:gsub("/+$", "")
    return shared or (above[home] and home) or nil
end

--- Seconds since 1970 for a date such as 2026-01-31T08:05:00.123Z, or nil.
function Files.time(text)
    if type(text) ~= "string" then return nil end
    local year, month, day, hour, minute, rest = text:match("^(%d%d%d%d)%-(%d%d)%-(%d%d)T(%d%d):(%d%d)(.*)$")
    if not year then return nil end
    local second, zone = rest:match("^:(%d%d%.?%d*)(.*)$")
    zone = zone or rest
    local offset = 0
    if zone ~= "Z" then
        local sign, hours, minutes = zone:match("^([+-])(%d%d):?(%d%d)$")
        if not sign then return nil end
        offset = (hours * 3600 + minutes * 60) * (sign == "-" and -1 or 1)
    end
    year, month, day = tonumber(year), tonumber(month), tonumber(day)
    -- Days from the civil calendar, with the year starting in March.
    if month <= 2 then year = year - 1 end
    local shifted = (month + 9) % 12
    local days = 365 * year + math.floor(year / 4) - math.floor(year / 100) + math.floor(year / 400)
        + math.floor((153 * shifted + 2) / 5) + day - 1 - 719468
    return days * 86400 + hour * 3600 + minute * 60 + (tonumber(second) or 0) - offset
end

function Files.date(time)
    return os.date("!%Y-%m-%dT%H:%M:%SZ", time)
end

local function text(value)
    return type(value) == "string" and value ~= "" and value or nil
end

local function number(value, low, high)
    if type(value) ~= "number" or value ~= value then return nil end
    return math.min(high, math.max(low, value))
end

--- What one file says about the book with this MD5. Nil when it says nothing or is only half there.
local function find(content, md5)
    local ok, data = pcall(rapidjson.decode, content)
    if not ok or type(data) ~= "table" or data.format ~= FORMAT or data.version ~= VERSION
            or type(data.books) ~= "table" then
        return nil
    end
    local latest
    for _, book in ipairs(data.books) do
        if type(book) == "table" and type(book.md5) == "string" and book.md5:lower() == md5 then
            local time, percent = Files.time(book.lastRead), number(book.percent, 0, 100)
            local fraction = number(book.fraction, 0, 1) or (percent and percent / 100)
            if time and fraction and (not latest or time > latest.time) then
                latest = {
                    time = time,
                    lastRead = book.lastRead,
                    device = text(data.device),
                    fraction = fraction,
                    percent = percent or math.floor(100 * fraction),
                    href = text(book.href),
                    progression = number(book.progression, 0, 1),
                    spine = number(book.spine, 1, math.huge),
                }
            end
        end
    end
    return latest
end

--- The latest place another device has for a book, or nil.
function Files.latest(root, own_id, md5)
    local folder, latest = root .. "/.reading", nil
    if not isFolder(folder) then return nil end
    for name in lfs.dir(folder) do
        -- Syncthing's conflict copies of our own file start with our id too.
        if name:match("^progress%-.*%.json$") and name:sub(1, 9 + #own_id) ~= "progress-" .. own_id then
            local content = util.readFromFile(folder .. "/" .. name, "rb")
            local place = content and find(content, md5)
            if place and (not latest or place.time > latest.time) then latest = place end
        end
    end
    return latest
end

--- Writes this device's file, when it says anything new. False when that failed.
function Files.write(root, own_id, device, books)
    local list = rapidjson.array({})
    for md5, book in pairs(books) do
        if book.root == root then
            table.insert(list, {
                md5 = md5,
                title = book.title,
                author = book.author or rapidjson.null,
                percent = book.percent,
                fraction = book.fraction,
                lastRead = book.lastRead,
                finished = book.finished == true,
                href = book.href,
                progression = book.progression,
                spine = book.spine,
            })
        end
    end
    local folder = root .. "/.reading"
    local path = folder .. "/progress-" .. own_id .. ".json"
    if #list == 0 and not lfs.attributes(path) then return true end
    table.sort(list, function(a, b) return a.md5 < b.md5 end)
    local content = rapidjson.encode(
        { format = FORMAT, version = VERSION, device = device, books = list },
        { sort_keys = true, pretty = true })
    if util.readFromFile(path, "rb") == content then return true end
    if not isFolder(folder) and not lfs.mkdir(folder) then return false end
    -- Another device must never get half a file.
    local unfinished = folder .. "/" .. own_id .. ".tmp"
    if not util.writeToFile(content, unfinished, true) then return false end
    return os.rename(unfinished, path) == true
end

return Files
