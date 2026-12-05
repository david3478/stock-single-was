cd /opt/stock; . ./.env
export MYSQL_PWD=$(aws ssm get-parameter --region ap-northeast-2 --name /stock-single-was/db-password --with-decryption --query Parameter.Value --output text)
for i in $(seq 1 90); do
  r=$(docker run --rm -e MYSQL_PWD mysql:8.4 mysql -h $DB_HOST -ussw -N -e "SELECT COUNT(*) FROM stock_single_was.orders WHERE status='RECEIVED'" </dev/null 2>/dev/null)
  [ "$r" = 0 ] && break; sleep 2
done
echo "RECEIVED=$r after ${i} checks $(date -u +%T)"; sleep 5
echo "trace cleared: $(curl -s -X DELETE localhost:8081/actuator/ordertrace)"
