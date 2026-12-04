// MongoDB 空数据卷首次启动时执行：为 OrderRouteService 创建业务库、受限账号及轨迹集合。
const taxiPassword = process.env.TAXI_MONGO_PASSWORD;
if (typeof taxiPassword !== "string" || !/^[a-f0-9]{48}$/.test(taxiPassword)) {
    throw new Error("TAXI_MONGO_PASSWORD 必须由 scripts/prepare-local.py 生成");
}

const taxiDatabase = db.getSiblingDB("taxi_agent");
taxiDatabase.createUser({
    user: "taxi_agent",
    pwd: taxiPassword,
    roles: [{ role: "readWrite", db: "taxi_agent" }]
});
taxiDatabase.createCollection("order_routes");
