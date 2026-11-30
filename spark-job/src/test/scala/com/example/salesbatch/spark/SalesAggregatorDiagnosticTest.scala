package com.example.salesbatch.spark

import java.math.BigDecimal
import java.net.{InetSocketAddress, Socket}
import java.util.Arrays

import scala.collection.JavaConverters._
import scala.util.Try

import com.example.salesbatch.common.{HBaseSalesRepository, RowKeys, SalesRecord, SalesSchema}
import org.apache.hadoop.hbase.{HBaseConfiguration, TableName}
import org.apache.hadoop.hbase.client.{Delete, Result, Scan}
import org.apache.hadoop.hbase.filter.{ByteArrayComparable, CompareFilter, Filter, RegexStringComparator, RowFilter}
import org.apache.hadoop.hbase.io.ImmutableBytesWritable
import org.apache.hadoop.hbase.mapreduce.{TableInputFormat, TableMapReduceUtil}
import org.apache.hadoop.hbase.util.Bytes
import org.apache.spark.{SparkConf, SparkContext}
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * TEMPORARY diagnostic for JAVAPOC-20 (the Spark 3 job reading 0 rows from HBase 2). It asserts nothing: it prints
 * "DIAG:" lines that say where the rows are lost (the splits, the filter, or the whole read path). Remove it when
 * JAVAPOC-20 is fixed.
 */
class SalesAggregatorDiagnosticTest {

  private val date = "20990105"

  private def hbaseReachable(): Boolean = Seq(2181, 16000, 16020).forall { port =>
    val socket = new Socket()
    try { socket.connect(new InetSocketAddress("localhost", port), 500); true }
    catch { case _: Exception => false }
    finally socket.close()
  }

  @Test(timeout = 300000) def whereAreTheRowsLost(): Unit = {
    assumeTrue("HBase is not running on localhost, skipping", hbaseReachable())

    println("DIAG: spark=" + org.apache.spark.SPARK_VERSION +
      " hadoop=" + org.apache.hadoop.util.VersionInfo.getVersion +
      " hbase=" + org.apache.hadoop.hbase.util.VersionInfo.getVersion +
      " scala=" + scala.util.Properties.versionNumberString +
      " java=" + System.getProperty("java.version"))
    println("DIAG: hbase.zookeeper.quorum=" + HBaseConfiguration.create().get("hbase.zookeeper.quorum"))

    val repo = new HBaseSalesRepository()
    repo.initSchema()
    def cleanUp(): Unit = {
      val raw = repo.connection().getTable(TableName.valueOf(SalesSchema.RAW_TABLE))
      try repo.loadRaw(date).asScala.foreach(r => raw.delete(new Delete(Bytes.toBytes(RowKeys.raw(r.getDate, r.getOrderId)))))
      finally raw.close()
    }
    try {
      cleanUp()
      repo.saveRaw(Arrays.asList(
        new SalesRecord(date, "D1", "P1", "EU", 2, new BigDecimal("10.50")),
        new SalesRecord(date, "D2", "P1", "EU", 3, new BigDecimal("15.75")),
        new SalesRecord(date, "D3", "P2", "US", 1, new BigDecimal("4.00"))))
      println("DIAG: the client reads back " + repo.loadRaw(date).size + " raw rows for " + date + " (3 were saved)")

      val sc = new SparkContext(new SparkConf().setMaster("local[2]").setAppName("diag").set("spark.ui.enabled", "false"))
      try {
        def rows(filter: Option[Filter]) = {
          val conf = HBaseConfiguration.create()
          conf.set(TableInputFormat.INPUT_TABLE, SalesSchema.RAW_TABLE)
          val scan = new Scan()
          scan.addFamily(SalesSchema.RAW_CF)
          filter.foreach(f => scan.setFilter(f))
          conf.set(TableInputFormat.SCAN, TableMapReduceUtil.convertScanToString(scan))
          sc.newAPIHadoopRDD(conf, classOf[TableInputFormat], classOf[ImmutableBytesWritable], classOf[Result])
        }
        val regex = RowKeys.rawDateRegex(date)

        val noFilter = rows(None)
        println("DIAG: partitions (splits) = " + noFilter.getNumPartitions)
        println("DIAG: count with NO filter (the whole table) = " + noFilter.count())

        val oldCtor = rows(Some(new RowFilter(CompareFilter.CompareOp.EQUAL, new RegexStringComparator(regex))))
        println("DIAG: count with the existing (deprecated) RowFilter constructor = " + oldCtor.count())

        val newCtor = Try {
          val opClass = Class.forName("org.apache.hadoop.hbase.CompareOperator")
          val equal = opClass.getField("EQUAL").get(null)
          val ctor = classOf[RowFilter].getConstructor(opClass, classOf[ByteArrayComparable])
          ctor.newInstance(equal.asInstanceOf[AnyRef], new RegexStringComparator(regex)).asInstanceOf[Filter]
        }
        println("DIAG: count with the CompareOperator RowFilter constructor = " +
          newCtor.map(f => rows(Some(f)).count().toString).getOrElse("n/a (HBase 1.x)"))
      } finally sc.stop()

      // The hypothesis: Spark 3 drops splits of length 0 (spark.hadoopRDD.ignoreEmptySplits=true by default).
      val sc2 = new SparkContext(new SparkConf().setMaster("local[2]").setAppName("diag2").set("spark.ui.enabled", "false")
        .set("spark.hadoopRDD.ignoreEmptySplits", "false"))
      try {
        val conf = HBaseConfiguration.create()
        conf.set(TableInputFormat.INPUT_TABLE, SalesSchema.RAW_TABLE)
        val scan = new Scan()
        scan.addFamily(SalesSchema.RAW_CF)
        conf.set(TableInputFormat.SCAN, TableMapReduceUtil.convertScanToString(scan))
        val rdd = sc2.newAPIHadoopRDD(conf, classOf[TableInputFormat], classOf[ImmutableBytesWritable], classOf[Result])
        println("DIAG: with ignoreEmptySplits=false: partitions = " + rdd.getNumPartitions + ", count (whole table) = " + rdd.count())
      } finally sc2.stop()
    } finally {
      cleanUp()
      repo.close()
    }
  }
}
