"""业务 Lua 回归：执行仓库实际脚本和 Java 生产报文，Redis 命令用确定性替身，不等同真实 Redis 服务。"""

import ctypes
import ctypes.util
import json
from pathlib import Path
import re
import textwrap
import unittest


ROOT = Path(__file__).resolve().parents[2]
LIBRARY = ctypes.util.find_library("lua5.4") or ctypes.util.find_library("lua5.3")


class NativeLua:
    """使用环境已有 Lua 动态库；不安装依赖、不连接服务器，测试状态仅存在于内存。"""

    def __init__(self):
        self.lib = ctypes.CDLL(LIBRARY)
        self.lib.luaL_newstate.restype = ctypes.c_void_p
        self.lib.luaL_openlibs.argtypes = [ctypes.c_void_p]
        self.lib.luaL_loadstring.argtypes = [ctypes.c_void_p, ctypes.c_char_p]
        self.lib.lua_pcallk.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.c_int, ctypes.c_int, ctypes.c_longlong, ctypes.c_void_p]
        self.lib.lua_type.argtypes = [ctypes.c_void_p, ctypes.c_int]
        self.lib.lua_toboolean.argtypes = [ctypes.c_void_p, ctypes.c_int]
        self.lib.lua_tonumberx.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.c_void_p]
        self.lib.lua_tonumberx.restype = ctypes.c_double
        self.lib.lua_tolstring.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.c_void_p]
        self.lib.lua_tolstring.restype = ctypes.c_char_p
        self.lib.lua_settop.argtypes = [ctypes.c_void_p, ctypes.c_int]
        self.lib.lua_close.argtypes = [ctypes.c_void_p]
        self.state = self.lib.luaL_newstate()
        self.lib.luaL_openlibs(self.state)
        self.eval(
            """
            store, expires, now = {}, {}, 0
            local function get(k)
                if expires[k] and expires[k] <= now then store[k],expires[k]=nil,nil end
                return store[k]
            end
            redis = {error_reply=function(msg) error(msg) end}
            redis.call = function(command,...)
                local a={...}; local k=a[1]; local value=get(k)
                if command=='GET' then
                    if value and type(value)~='string' then error('wrong key type') end
                    return value or false
                elseif command=='TYPE' then return {ok=not value and 'none' or type(value)=='table' and 'zset' or 'string'}
                elseif command=='EXISTS' then return value and 1 or 0
                elseif command=='SET' then
                    local nx=false; local ttl=nil
                    for i=3,#a do
                        if a[i]=='NX' then nx=true elseif a[i]=='EX' then ttl=tonumber(a[i+1])*1000 elseif a[i]=='PX' then ttl=tonumber(a[i+1]) end
                    end
                    if nx and value then return false end
                    store[k]=a[2]; expires[k]=ttl and now+ttl or nil; return 'OK'
                elseif command=='DEL' then
                    local n=0
                    for _,key in ipairs(a) do if get(key) then n=n+1 end; store[key],expires[key]=nil,nil end
                    return n
                elseif command=='PTTL' then return not value and -2 or not expires[k] and -1 or expires[k]-now
                elseif command=='PEXPIRE' or command=='EXPIRE' then
                    if not value then return 0 end
                    expires[k]=now+tonumber(a[2])*(command=='EXPIRE' and 1000 or 1); return 1
                elseif command=='ZADD' then
                    if value and type(value)~='table' then error('wrong key type') end
                    value=value or {}; store[k]=value; local pos=a[2]=='NX' and 3 or 2
                    if a[2]=='NX' and value[a[pos+1]] then return 0 end
                    local existed=value[a[pos+1]]~=nil; value[a[pos+1]]=tonumber(a[pos]); return existed and 0 or 1
                elseif command=='ZREM' then
                    if not value then return 0 end
                    local found=value[a[2]]~=nil; value[a[2]]=nil
                    if next(value)==nil then store[k],expires[k]=nil,nil end
                    return found and 1 or 0
                elseif command=='ZCARD' then
                    local n=0; if value then for _ in pairs(value) do n=n+1 end end; return n
                elseif command=='ZSCORE' then return value and value[a[2]] or false
                elseif command=='RENAME' then
                    if not value then error('missing source') end
                    store[a[2]],expires[a[2]]=value,expires[k]; store[k],expires[k]=nil,nil; return 'OK'
                end
                error('unsupported redis test command '..command)
            end
            return true
            """
        )

    def close(self):
        self.lib.lua_close(self.state)

    def eval(self, code):
        """执行真实 Lua 语法，错误向上抛出，返回值只允许测试所需的标量类型。"""
        self.lib.lua_settop(self.state, 0)
        status = self.lib.luaL_loadstring(self.state, code.encode("utf-8"))
        if status == 0:
            status = self.lib.lua_pcallk(self.state, 0, 1, 0, 0, None)
        if status:
            raise RuntimeError(self.lib.lua_tolstring(self.state, -1, None).decode("utf-8"))
        kind = self.lib.lua_type(self.state, -1)
        if kind == 1:
            return bool(self.lib.lua_toboolean(self.state, -1))
        if kind == 3:
            return self.lib.lua_tonumberx(self.state, -1, None)
        if kind == 4:
            return self.lib.lua_tolstring(self.state, -1, None).decode("utf-8")
        return None

    def run(self, script, keys, args):
        """参数按 Java RedisScript 协议传入，字符串以受控 ASCII 字面量编码。"""
        table = lambda values: "{" + ",".join(json.dumps(str(value)) for value in values) + "}"
        return self.eval("local KEYS=" + table(keys) + ";local ARGV=" + table(args) + ";return (function()\n" + script + "\nend)()")

    def call(self, name, *args):
        return self.eval("return redis.call(" + ",".join(json.dumps(str(value)) for value in (name, *args)) + ")")


def script(name, filename):
    """只从当前源码读取文本块；手写测试脚本不能替代生产实现。"""
    source = (ROOT / "src/main/java/com/fancy/taxiagent" / filename).read_text(encoding="utf-8")
    match = re.search(r"\b" + name + r'\s*=\s*(?:new DefaultRedisScript<>|script)\("""(.*?)""",\s*Long\.class\)', source, re.S)
    if not match:
        raise AssertionError("生产脚本未找到：" + name)
    return textwrap.dedent(match.group(1))


@unittest.skipUnless(LIBRARY, "环境未提供原生 Lua 库")
class BusinessLuaTest(unittest.TestCase):
    def setUp(self):
        self.lua = NativeLua()
        self.apply = script("APPLY", "service/base/TicketPoolIndex.java")
        self.publish = script("PUBLISH", "service/base/TicketPoolIndex.java")

    def tearDown(self):
        self.lua.close()

    def test_late_driver_release_keeps_another_order(self):
        """比较与释放必须原子执行，旧订单不能清除另一笔司机占用。"""
        self.lua.call("SET", "driver", "1002")
        source = script("SET_STRING_IF_MATCH", "util/RedisScripts.java")
        self.assertEqual(0, self.lua.run(source, ["driver"], ["1001", "__IDLE__", "21600"]))
        self.assertEqual("1002", self.lua.call("GET", "driver"))

    def test_driver_precheck_only_reserves_one_driver(self):
        """实际抢单脚本拒绝同司机第二笔预占，数据库约束另由 Java 回归验证。"""
        source = script("GRAB_ORDER_ATOMIC", "util/RedisScripts.java")
        for key in ("order1", "order2"):
            self.lua.call("SET", key, "10")
        self.lua.call("SET", "driver", "__IDLE__")
        self.assertEqual(1, self.lua.run(source, ["order1", "driver"], ["10", "__IDLE__", "1001", "21600"]))
        self.assertEqual(-2, self.lua.run(source, ["order2", "driver"], ["10", "__IDLE__", "1002", "21600"]))

    def test_cold_increment_does_not_publish_partial_ready(self):
        """只同步一条工单不能发布完整池标记。"""
        self.lua.run(self.apply, ["data", "ready"], ["1", "0000000000000000001", "0", "100", "0", "0", "1"])
        self.assertFalse(self.lua.call("GET", "ready"))
        self.assertEqual(0, self.lua.call("ZCARD", "data"))

    def test_continuous_updates_keep_original_expiry_and_reject_gaps(self):
        """连续更新保持完整集合及原期限，漏批次必须使完整标记失效。"""
        self.lua.call("ZADD", "data", "100", "0000000000000000001")
        self.lua.call("SET", "ready", "0", "PX", "10000")
        self.lua.eval("now=5000;return true")
        self.lua.run(self.apply, ["data", "ready"], ["1", "0000000000000000002", "0", "101", "0", "0", "1"])
        self.assertEqual("1", self.lua.call("GET", "ready"))
        self.assertEqual(5000, self.lua.call("PTTL", "ready"))
        self.lua.run(self.apply, ["data", "ready"], ["1", "0000000000000000003", "0", "102", "0", "2", "3"])
        self.assertFalse(self.lua.call("GET", "ready"))

    def test_late_update_and_incomplete_publish_cannot_replace_newer_data(self):
        """旧版本不能回退新内容，临时集合过期或缺项时不能发布 READY。"""
        self.lua.call("SET", "ready", "9007199254740993", "PX", "10000")
        self.lua.call("ZADD", "data", "100", "existing")
        self.lua.run(self.apply, ["data", "ready"], ["1", "old", "0", "1", "0", "9007199254740991", "9007199254740992"])
        self.assertEqual("9007199254740993", self.lua.call("GET", "ready"))
        self.assertEqual(1, self.lua.call("ZCARD", "data"))
        self.assertEqual(0, self.lua.run(self.publish, ["data", "ready", "missing"], ["9007199254740994", "10000", "2"]))
        self.assertEqual("9007199254740993", self.lua.call("GET", "ready"))

    def test_java_production_packets_execute_with_matching_parameters(self):
        """生产 Java 的实际参数与 Lua 接口对齐，全量发布只在完整临时集合存在时成功。"""
        data = json.loads((ROOT / "target/business-lua-packets.json").read_text(encoding="utf-8"))
        packets = {item["kind"]: item for item in data["packets"]}
        for kind, current in (("grab", script("GRAB_ORDER_ATOMIC", "util/RedisScripts.java")), ("apply", self.apply), ("publish", self.publish)):
            self.assertEqual(current.strip(), packets[kind]["script"].strip(), "测试报文不是当前脚本")
        grab = packets["grab"]
        self.lua.call("SET", grab["keys"][0], "10"); self.lua.call("SET", grab["keys"][1], "__IDLE__")
        self.assertEqual(1, self.lua.run(grab["script"], grab["keys"], grab["args"]))
        cold = packets["apply"]
        self.lua.run(cold["script"], cold["keys"], cold["args"])
        self.assertFalse(self.lua.call("GET", cold["keys"][1]))
        pub = packets["publish"]
        for member, score in data["staged"][pub["keys"][2]].items():
            self.lua.call("ZADD", pub["keys"][2], score, member)
        self.assertEqual(1, self.lua.run(pub["script"], pub["keys"], pub["args"]))
        self.assertEqual(pub["args"][0], self.lua.call("GET", pub["keys"][1]))
        self.assertEqual(int(pub["args"][2]), self.lua.call("ZCARD", pub["keys"][0]))


if __name__ == "__main__":
    unittest.main()
